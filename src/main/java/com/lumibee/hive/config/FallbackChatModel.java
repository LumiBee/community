package com.lumibee.hive.config;

import lombok.extern.log4j.Log4j2;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.util.Assert;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 支持按序自动切换备选模型的 {@link ChatModel} 包装器：
 * 优先使用主模型，当触发“用完即停”额度耗尽、限流或服务端异常时按顺序自动切换到备选模型，
 * 并在冷却期内保持使用当前可用模型，避免每次请求重复探测已不可用的模型。
 */
@Log4j2
public class FallbackChatModel implements ChatModel {

    private static final int MAX_CAUSE_DEPTH = 10;
    private static final Pattern STATUS_CODE_PATTERN = Pattern.compile(
            "(?i)(?:^|\\b(?:http|status(?:\\s*code)?)\\s*[:=]?\\s*)(401|402|403|404|429|5\\d{2})\\b|\\b(401|402|403|404|429|5\\d{2})\\s*-\\s*\\{");

    private static final List<String> NO_FALLBACK_KEYWORDS = List.of(
            "invalid_api_key", "invalidapikey", "datainspectionfailed",
            "context_length_exceeded", "maximum context length", "invalid_request_error");

    private static final List<String> QUOTA_OR_UNAVAILABLE_KEYWORDS = List.of(
            "allocationquota", "freetieronly", "free_tier", "free tier",
            "quota", "arrearage", "insufficient_balance", "insufficient balance",
            "accessdenied", "access_denied", "access denied",
            "model_not_found", "modelnotfound", "model does not exist",
            "not authorized", "额度", "配额", "余额不足", "用完即停", "已停用");

    private static final List<String> TRANSIENT_KEYWORDS = List.of(
            "throttl", "rate_limit", "rate limit", "too many requests",
            "overloaded", "service unavailable", "bad gateway", "gateway timeout",
            "timed out", "timeout", "connection reset", "connection refused");

    private final ChatModel delegate;
    private final List<String> modelChain;
    private final Duration quotaCooldown;
    private final Duration transientCooldown;
    private final Clock clock;
    private final ConcurrentHashMap<String, Instant> cooldownUntil = new ConcurrentHashMap<>();
    private final AtomicReference<String> activeModel;

    public FallbackChatModel(ChatModel delegate, ChatModelFallbackProperties properties) {
        this(
                delegate,
                buildModelChain(delegate, properties != null ? properties.getModels() : List.of()),
                properties != null && properties.getQuotaCooldown() != null
                        ? properties.getQuotaCooldown() : Duration.ofHours(6),
                properties != null && properties.getTransientCooldown() != null
                        ? properties.getTransientCooldown() : Duration.ofMinutes(5),
                Clock.systemUTC());
    }

    FallbackChatModel(
            ChatModel delegate,
            List<String> modelChain,
            Duration quotaCooldown,
            Duration transientCooldown,
            Clock clock) {
        Assert.notNull(delegate, "delegate ChatModel cannot be null");
        Assert.notNull(clock, "clock cannot be null");
        List<String> normalized = normalizeModels(modelChain);
        Assert.notEmpty(normalized, "modelChain must contain at least one model");

        this.delegate = delegate;
        this.modelChain = Collections.unmodifiableList(normalized);
        this.quotaCooldown = quotaCooldown != null ? quotaCooldown : Duration.ofHours(6);
        this.transientCooldown = transientCooldown != null ? transientCooldown : Duration.ofMinutes(5);
        this.clock = clock;
        this.activeModel = new AtomicReference<>(this.modelChain.get(0));
    }

    private static List<String> buildModelChain(ChatModel delegate, List<String> fallbackModels) {
        List<String> combined = new ArrayList<>();
        ChatOptions defaultOptions = delegate != null ? delegate.getDefaultOptions() : null;
        if (defaultOptions != null && defaultOptions.getModel() != null && !defaultOptions.getModel().isBlank()) {
            combined.add(defaultOptions.getModel());
        }
        if (fallbackModels != null) {
            combined.addAll(fallbackModels);
        }
        return combined;
    }

    private static List<String> normalizeModels(List<String> rawModels) {
        Set<String> dedup = new LinkedHashSet<>();
        if (rawModels != null) {
            for (String model : rawModels) {
                if (model != null) {
                    String trimmed = model.trim();
                    if (!trimmed.isEmpty()) {
                        dedup.add(trimmed);
                    }
                }
            }
        }
        return new ArrayList<>(dedup);
    }

    public String getActiveModel() {
        return activeModel.get();
    }

    public List<String> getModelChain() {
        return modelChain;
    }

    public Map<String, Instant> getCooldownSnapshot() {
        Instant now = clock.instant();
        Map<String, Instant> snapshot = new LinkedHashMap<>();
        for (String model : modelChain) {
            Instant until = cooldownUntil.get(model);
            if (until != null && until.isAfter(now)) {
                snapshot.put(model, until);
            }
        }
        return Collections.unmodifiableMap(snapshot);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        List<String> candidates = resolveCandidates(prompt);
        for (int i = 0; i < candidates.size(); i++) {
            String modelName = candidates.get(i);
            try {
                ChatResponse response = delegate.call(withModel(prompt, modelName));
                markHealthy(modelName);
                return response;
            } catch (RuntimeException ex) {
                FailureDisposition disposition = classifyFailure(ex);
                applyCooldown(modelName, disposition);
                if (disposition == FailureDisposition.NO_FALLBACK || i + 1 >= candidates.size()) {
                    throw ex;
                }
                String nextModel = candidates.get(i + 1);
                log.warn("模型 {} 同步调用失败（{}），自动切换至下一个候选模型 {}。原因: {}",
                        modelName, disposition, nextModel, summarizeError(ex));
            }
        }
        throw new IllegalStateException("No candidate chat models available");
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.defer(() -> streamWithCandidate(prompt, resolveCandidates(prompt), 0));
    }

    private Flux<ChatResponse> streamWithCandidate(Prompt prompt, List<String> candidates, int index) {
        String modelName = candidates.get(index);
        AtomicBoolean emittedMeaningful = new AtomicBoolean(false);

        return Flux.defer(() -> delegate.stream(withModel(prompt, modelName)))
                .doOnNext(resp -> {
                    if (hasMeaningfulContent(resp) && emittedMeaningful.compareAndSet(false, true)) {
                        markHealthy(modelName);
                    }
                })
                .onErrorResume(error -> {
                    FailureDisposition disposition = classifyFailure(error);
                    applyCooldown(modelName, disposition);
                    if (emittedMeaningful.get()
                            || disposition == FailureDisposition.NO_FALLBACK
                            || index + 1 >= candidates.size()) {
                        return Flux.error(error);
                    }
                    String nextModel = candidates.get(index + 1);
                    log.warn("模型 {} 流式调用在首字输出前失败（{}），自动切换至下一个候选模型 {}。原因: {}",
                            modelName, disposition, nextModel, summarizeError(error));
                    return streamWithCandidate(prompt, candidates, index + 1);
                });
    }

    @Override
    public ChatOptions getDefaultOptions() {
        String preferredModel = resolvePreferredModel();
        ChatOptions base = delegate.getDefaultOptions();
        if (base instanceof OpenAiChatOptions openAiOptions) {
            OpenAiChatOptions copy = openAiOptions.copy();
            copy.setModel(preferredModel);
            return copy;
        }
        if (base instanceof DefaultToolCallingChatOptions toolOptions) {
            DefaultToolCallingChatOptions copy = toolOptions.copy();
            copy.setModel(preferredModel);
            return copy;
        }
        if (base != null) {
            OpenAiChatOptions copy = ModelOptionsUtils.copyToTarget(base, ChatOptions.class, OpenAiChatOptions.class);
            copy.setModel(preferredModel);
            return copy;
        }
        return OpenAiChatOptions.builder().model(preferredModel).build();
    }

    private String resolvePreferredModel() {
        List<String> candidates = resolveCandidates();
        return candidates.get(0);
    }

    List<String> resolveCandidates(Prompt prompt) {
        List<String> base = resolveCandidates();
        if (prompt == null || prompt.getOptions() == null) {
            return base;
        }
        String requested = prompt.getOptions().getModel();
        if (requested == null || requested.isBlank()) {
            return base;
        }
        Instant until = cooldownUntil.get(requested);
        if (until != null && until.isAfter(clock.instant())) {
            return base;
        }
        List<String> prioritized = new ArrayList<>();
        prioritized.add(requested);
        for (String model : base) {
            if (!model.equals(requested)) {
                prioritized.add(model);
            }
        }
        return prioritized;
    }

    List<String> resolveCandidates() {
        Instant now = clock.instant();
        List<String> available = new ArrayList<>();
        for (String model : modelChain) {
            Instant until = cooldownUntil.get(model);
            if (until == null || !until.isAfter(now)) {
                if (until != null) {
                    cooldownUntil.remove(model, until);
                }
                available.add(model);
            }
        }
        if (!available.isEmpty()) {
            return available;
        }

        // 所有模型均处于冷却期时按最早到期顺序探测，避免整体死锁
        List<String> allModels = new ArrayList<>(modelChain);
        allModels.sort(Comparator.comparing(m -> cooldownUntil.getOrDefault(m, Instant.EPOCH)));
        return allModels;
    }

    private Prompt withModel(Prompt original, String modelName) {
        ChatOptions options = original.getOptions();
        ChatOptions updatedOptions;
        if (options instanceof OpenAiChatOptions openAiOptions) {
            OpenAiChatOptions copy = openAiOptions.copy();
            copy.setModel(modelName);
            updatedOptions = copy;
        } else if (options instanceof DefaultToolCallingChatOptions toolOptions) {
            DefaultToolCallingChatOptions copy = toolOptions.copy();
            copy.setModel(modelName);
            updatedOptions = copy;
        } else if (options instanceof ToolCallingChatOptions toolOptions) {
            OpenAiChatOptions copy = ModelOptionsUtils.copyToTarget(
                    toolOptions, ToolCallingChatOptions.class, OpenAiChatOptions.class);
            copy.setModel(modelName);
            updatedOptions = copy;
        } else if (options != null) {
            OpenAiChatOptions copy = ModelOptionsUtils.copyToTarget(
                    options, ChatOptions.class, OpenAiChatOptions.class);
            copy.setModel(modelName);
            updatedOptions = copy;
        } else {
            ChatOptions base = delegate.getDefaultOptions();
            if (base instanceof OpenAiChatOptions openAiBase) {
                OpenAiChatOptions copy = openAiBase.copy();
                copy.setModel(modelName);
                updatedOptions = copy;
            } else if (base instanceof DefaultToolCallingChatOptions toolBase) {
                DefaultToolCallingChatOptions copy = toolBase.copy();
                copy.setModel(modelName);
                updatedOptions = copy;
            } else {
                updatedOptions = OpenAiChatOptions.builder().model(modelName).build();
            }
        }
        return new Prompt(original.getInstructions(), updatedOptions);
    }

    private boolean hasMeaningfulContent(ChatResponse resp) {
        if (resp == null || resp.getResult() == null || resp.getResult().getOutput() == null) {
            return false;
        }
        AssistantMessage out = resp.getResult().getOutput();
        boolean hasText = out.getText() != null && !out.getText().isEmpty();
        boolean hasTools = out.getToolCalls() != null && !out.getToolCalls().isEmpty();
        return hasText || hasTools;
    }

    private void markHealthy(String modelName) {
        cooldownUntil.remove(modelName);
        String prev = activeModel.getAndSet(modelName);
        if (prev != null && !prev.equals(modelName)) {
            log.info("AI 对话模型已切换: {} -> {}", prev, modelName);
        }
    }

    private void applyCooldown(String modelName, FailureDisposition disposition) {
        if (disposition == FailureDisposition.QUOTA_OR_UNAVAILABLE && !quotaCooldown.isNegative() && !quotaCooldown.isZero()) {
            cooldownUntil.put(modelName, clock.instant().plus(quotaCooldown));
        } else if (disposition == FailureDisposition.TRANSIENT_FAILURE && !transientCooldown.isNegative() && !transientCooldown.isZero()) {
            cooldownUntil.put(modelName, clock.instant().plus(transientCooldown));
        }
    }

    FailureDisposition classifyFailure(Throwable error) {
        if (error == null) {
            return FailureDisposition.FALLBACK_WITHOUT_COOLDOWN;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Integer> statusCodes = new ArrayList<>();
        StringBuilder textBuilder = new StringBuilder();
        boolean transientExceptionType = false;

        Throwable current = error;
        int depth = 0;
        while (current != null && depth < MAX_CAUSE_DEPTH && visited.add(current)) {
            if (current instanceof RestClientResponseException rce) {
                statusCodes.add(rce.getStatusCode().value());
                appendLower(textBuilder, rce.getResponseBodyAsString());
            } else if (current instanceof WebClientResponseException wce) {
                statusCodes.add(wce.getStatusCode().value());
                appendLower(textBuilder, wce.getResponseBodyAsString());
            }
            if (current instanceof TransientAiException
                    || current instanceof ResourceAccessException
                    || current instanceof WebClientRequestException
                    || current instanceof TimeoutException
                    || current instanceof IOException) {
                transientExceptionType = true;
            }
            String message = current.getMessage();
            if (message != null && !message.isBlank()) {
                appendLower(textBuilder, message);
                extractStatusCodes(message, statusCodes);
            }
            current = current.getCause();
            depth++;
        }

        String combinedText = textBuilder.toString();

        if (statusCodes.contains(400) || statusCodes.contains(401) || containsAny(combinedText, NO_FALLBACK_KEYWORDS)) {
            return FailureDisposition.NO_FALLBACK;
        }
        // 优先识别额度耗尽/停用等硬限制（百炼部分配额耗尽错误可能伴随 429 状态码）
        if (containsAny(combinedText, QUOTA_OR_UNAVAILABLE_KEYWORDS)
                || statusCodes.contains(402)
                || statusCodes.contains(403)
                || statusCodes.contains(404)) {
            return FailureDisposition.QUOTA_OR_UNAVAILABLE;
        }
        if (transientExceptionType
                || hasTransientStatusCode(statusCodes)
                || containsAny(combinedText, TRANSIENT_KEYWORDS)) {
            return FailureDisposition.TRANSIENT_FAILURE;
        }
        return FailureDisposition.FALLBACK_WITHOUT_COOLDOWN;
    }

    private static void appendLower(StringBuilder sb, String text) {
        if (text != null && !text.isBlank()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(text.toLowerCase(Locale.ROOT));
        }
    }

    private static void extractStatusCodes(String message, List<Integer> statusCodes) {
        Matcher matcher = STATUS_CODE_PATTERN.matcher(message);
        while (matcher.find()) {
            String codeStr = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            if (codeStr != null) {
                statusCodes.add(Integer.parseInt(codeStr));
            }
        }
    }

    private static boolean containsAny(String text, List<String> keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasTransientStatusCode(List<Integer> statusCodes) {
        for (int code : statusCodes) {
            if (code == 429 || (code >= 500 && code < 600)) {
                return true;
            }
        }
        return false;
    }

    private static String summarizeError(Throwable error) {
        if (error == null || error.getMessage() == null) {
            return "unknown error";
        }
        String msg = error.getMessage().replaceAll("\\s+", " ").trim();
        return msg.length() > 200 ? msg.substring(0, 200) + "..." : msg;
    }

    enum FailureDisposition {
        NO_FALLBACK,
        QUOTA_OR_UNAVAILABLE,
        TRANSIENT_FAILURE,
        FALLBACK_WITHOUT_COOLDOWN
    }
}
