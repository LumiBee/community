package com.lumibee.hive.config;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FallbackChatModelTest {

    private static final List<String> FULL_CHAIN = List.of(
            "qwen4-max",
            "glm-5.4",
            "kimi-k3.1-pro",
            "deepseek-v4.1-flash-1214",
            "deepseek-v4.1-flash-1017");

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        private MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            now.updateAndGet(cur -> cur.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @Test
    void primarySuccessUsesQwen4MaxAndPreservesChatOptions() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getDefaultOptions()).thenReturn(
                OpenAiChatOptions.builder().model("qwen4-max").temperature(0.7).topP(0.9).build());

        List<Prompt> capturedPrompts = new ArrayList<>();
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            Prompt p = inv.getArgument(0);
            capturedPrompts.add(p);
            return textResponse("ok-" + p.getOptions().getModel());
        });

        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        FallbackChatModel model = new FallbackChatModel(
                delegate, FULL_CHAIN, Duration.ofHours(6), Duration.ofMinutes(5), clock);

        OpenAiChatOptions openAiOpts = OpenAiChatOptions.builder()
                .model("qwen4-max")
                .temperature(0.4)
                .topP(0.85)
                .build();
        ChatResponse r1 = model.call(new Prompt("hello", openAiOpts));
        assertEquals("ok-qwen4-max", r1.getResult().getOutput().getText());
        assertEquals(1, capturedPrompts.size());
        OpenAiChatOptions sentOpenAi = assertInstanceOf(OpenAiChatOptions.class, capturedPrompts.get(0).getOptions());
        assertEquals("qwen4-max", sentOpenAi.getModel());
        assertEquals(0.4, sentOpenAi.getTemperature());
        assertEquals(0.85, sentOpenAi.getTopP());

        ToolCallback dummyTool = mock(ToolCallback.class);
        org.springframework.ai.model.tool.ToolCallingChatOptions toolOpts = DefaultToolCallingChatOptions.builder()
                .model("qwen4-max")
                .toolCallbacks(List.of(dummyTool))
                .internalToolExecutionEnabled(false)
                .build();
        ChatResponse r2 = model.call(new Prompt("tool-call", toolOpts));
        assertEquals("ok-qwen4-max", r2.getResult().getOutput().getText());
        DefaultToolCallingChatOptions sentToolOpts = assertInstanceOf(
                DefaultToolCallingChatOptions.class, capturedPrompts.get(1).getOptions());
        assertEquals("qwen4-max", sentToolOpts.getModel());
        assertEquals(Boolean.FALSE, sentToolOpts.getInternalToolExecutionEnabled());
        assertEquals(1, sentToolOpts.getToolCallbacks().size());
        assertSame(dummyTool, sentToolOpts.getToolCallbacks().get(0));
    }

    @Test
    void quotaExhaustionSwitchesToGlm54AndCachesCooldownForSubsequentRequests() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("qwen4-max").build());

        List<String> requestedModels = new ArrayList<>();
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            Prompt p = inv.getArgument(0);
            String m = p.getOptions().getModel();
            requestedModels.add(m);
            if ("qwen4-max".equals(m)) {
                throw new NonTransientAiException(
                        "403 - {\"error\":{\"code\":\"AllocationQuota.FreeTierOnly\",\"message\":\"Free tier quota exhausted\"}}");
            }
            return textResponse("from-" + m);
        });

        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        FallbackChatModel model = new FallbackChatModel(
                delegate, FULL_CHAIN, Duration.ofHours(6), Duration.ofMinutes(5), clock);

        ChatResponse first = model.call(new Prompt("q1"));
        assertEquals("from-glm-5.4", first.getResult().getOutput().getText());
        assertEquals(List.of("qwen4-max", "glm-5.4"), requestedModels);
        assertEquals("glm-5.4", model.getActiveModel());
        assertTrue(model.getCooldownSnapshot().containsKey("qwen4-max"));

        requestedModels.clear();
        ChatResponse second = model.call(new Prompt("q2"));
        assertEquals("from-glm-5.4", second.getResult().getOutput().getText());
        assertEquals(List.of("glm-5.4"), requestedModels);
        assertEquals("glm-5.4", model.getDefaultOptions().getModel());
    }

    @Test
    void cascadesThroughAllModelsUntilFinalDeepSeekModelSucceeds() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("qwen4-max").build());

        List<String> requestedModels = new ArrayList<>();
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String m = inv.getArgument(0, Prompt.class).getOptions().getModel();
            requestedModels.add(m);
            return switch (m) {
                case "qwen4-max" -> throw new NonTransientAiException("403 - {\"error\":{\"code\":\"AllocationQuota.FreeTierOnly\"}}");
                case "glm-5.4" -> throw new TransientAiException("429 - Too Many Requests");
                case "kimi-k3.1-pro" -> throw new TransientAiException("503 Service Unavailable");
                case "deepseek-v4.1-flash-1214" -> throw new NonTransientAiException("403 - {\"error\":{\"message\":\"用完即停\"}}");
                default -> textResponse("ok-" + m);
            };
        });

        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        FallbackChatModel model = new FallbackChatModel(
                delegate, FULL_CHAIN, Duration.ofHours(6), Duration.ofMinutes(5), clock);

        ChatResponse response = model.call(new Prompt("cascade"));
        assertEquals("ok-deepseek-v4.1-flash-1017", response.getResult().getOutput().getText());
        assertEquals(FULL_CHAIN, requestedModels);
        assertEquals("deepseek-v4.1-flash-1017", model.getActiveModel());
    }

    @Test
    void cooldownExpiryRestoresHigherPriorityModelProbe() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("qwen4-max").build());

        AtomicReference<Boolean> qwenHealthy = new AtomicReference<>(false);
        List<String> requestedModels = new ArrayList<>();
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String m = inv.getArgument(0, Prompt.class).getOptions().getModel();
            requestedModels.add(m);
            if ("qwen4-max".equals(m) && !qwenHealthy.get()) {
                throw new TransientAiException("429 rate limit exceeded");
            }
            return textResponse("ok-" + m);
        });

        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        FallbackChatModel model = new FallbackChatModel(
                delegate, FULL_CHAIN, Duration.ofHours(6), Duration.ofMinutes(5), clock);

        assertEquals("ok-glm-5.4", model.call(new Prompt("1")).getResult().getOutput().getText());
        assertEquals(List.of("qwen4-max", "glm-5.4"), requestedModels);

        requestedModels.clear();
        clock.advance(Duration.ofMinutes(4));
        assertEquals("ok-glm-5.4", model.call(new Prompt("2")).getResult().getOutput().getText());
        assertEquals(List.of("glm-5.4"), requestedModels);

        qwenHealthy.set(true);
        requestedModels.clear();
        clock.advance(Duration.ofMinutes(2));
        assertEquals("ok-qwen4-max", model.call(new Prompt("3")).getResult().getOutput().getText());
        assertEquals(List.of("qwen4-max"), requestedModels);
        assertEquals("qwen4-max", model.getActiveModel());
        assertFalse(model.getCooldownSnapshot().containsKey("qwen4-max"));
    }

    @Test
    void allModelsInCooldownProbesByEarliestExpiryAndClearsRecoveredModel() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("qwen4-max").build());

        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        FallbackChatModel model = new FallbackChatModel(
                delegate, List.of("qwen4-max", "glm-5.4"), Duration.ofHours(6), Duration.ofMinutes(5), clock);

        // 先让 qwen4-max 触发 6 小时冷却，随后让 glm-5.4 触发 5 分钟冷却
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String m = inv.getArgument(0, Prompt.class).getOptions().getModel();
            if ("qwen4-max".equals(m)) {
                throw new NonTransientAiException("403 - {\"error\":{\"code\":\"AllocationQuota.FreeTierOnly\"}}");
            }
            throw new TransientAiException("503 Service Unavailable");
        });
        assertThrows(TransientAiException.class, () -> model.call(new Prompt("both-fail")));
        assertEquals(2, model.getCooldownSnapshot().size());

        // 全部处于冷却期时，优先探测最早到期的 glm-5.4，且恢复后清除其冷却记录
        List<String> probeOrder = new ArrayList<>();
        when(delegate.call(any(Prompt.class))).thenAnswer(inv -> {
            String m = inv.getArgument(0, Prompt.class).getOptions().getModel();
            probeOrder.add(m);
            return textResponse("recovered-" + m);
        });

        ChatResponse recovered = model.call(new Prompt("probe"));
        assertEquals("recovered-glm-5.4", recovered.getResult().getOutput().getText());
        assertEquals(List.of("glm-5.4"), probeOrder);
        assertFalse(model.getCooldownSnapshot().containsKey("glm-5.4"));
        assertTrue(model.getCooldownSnapshot().containsKey("qwen4-max"));
    }

    @Test
    void invalidApiKeyAndDataInspectionFailFastWithoutFallbackOrCooldown() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("qwen4-max").build());

        List<String> requestedModels = new ArrayList<>();
        when(delegate.call(any(Prompt.class)))
                .thenAnswer(inv -> {
                    requestedModels.add(inv.getArgument(0, Prompt.class).getOptions().getModel());
                    throw new NonTransientAiException("401 - {\"error\":{\"code\":\"InvalidApiKey\"}}");
                })
                .thenAnswer(inv -> {
                    requestedModels.add(inv.getArgument(0, Prompt.class).getOptions().getModel());
                    throw new NonTransientAiException("400 - {\"error\":{\"code\":\"DataInspectionFailed\"}}");
                });

        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        FallbackChatModel model = new FallbackChatModel(
                delegate, FULL_CHAIN, Duration.ofHours(6), Duration.ofMinutes(5), clock);

        assertThrows(NonTransientAiException.class, () -> model.call(new Prompt("bad-key")));
        assertThrows(NonTransientAiException.class, () -> model.call(new Prompt("unsafe-content")));
        assertEquals(List.of("qwen4-max", "qwen4-max"), requestedModels);
        assertTrue(model.getCooldownSnapshot().isEmpty());
    }

    @Test
    void streamFallsBackBeforeFirstTokenAndDoesNotReplayAfterPartialOutput() {
        ChatModel delegate = mock(ChatModel.class);
        when(delegate.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("qwen4-max").build());

        WebClientResponseException forbidden = WebClientResponseException.create(
                HttpStatus.FORBIDDEN.value(),
                "Forbidden",
                HttpHeaders.EMPTY,
                "{\"error\":{\"code\":\"AllocationQuota.FreeTierOnly\"}}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);

        List<String> streamModels = new ArrayList<>();
        when(delegate.stream(any(Prompt.class))).thenAnswer(inv -> {
            String m = inv.getArgument(0, Prompt.class).getOptions().getModel();
            streamModels.add(m);
            if ("qwen4-max".equals(m)) {
                return Flux.error(forbidden);
            }
            return Flux.just(textResponse("hel"), textResponse("lo"));
        });

        MutableClock clock = new MutableClock(Instant.parse("2026-12-16T08:00:00Z"));
        FallbackChatModel model = new FallbackChatModel(
                delegate, FULL_CHAIN, Duration.ofHours(6), Duration.ofMinutes(5), clock);

        List<String> chunks = model.stream(new Prompt("stream-1"))
                .map(r -> r.getResult().getOutput().getText())
                .collectList()
                .block();
        assertEquals(List.of("hel", "lo"), chunks);
        assertEquals(List.of("qwen4-max", "glm-5.4"), streamModels);
        assertEquals("glm-5.4", model.getActiveModel());

        // 若已输出正文 chunk 后中途断流，应直接传播错误，不得切换并重放备选模型
        streamModels.clear();
        when(delegate.stream(any(Prompt.class))).thenAnswer(inv -> {
            String m = inv.getArgument(0, Prompt.class).getOptions().getModel();
            streamModels.add(m);
            return Flux.concat(
                    Flux.just(textResponse("partial")),
                    Flux.error(new TransientAiException("502 Bad Gateway")));
        });

        List<String> received = new ArrayList<>();
        assertThrows(TransientAiException.class, () -> model.stream(new Prompt("stream-2"))
                .doOnNext(r -> received.add(r.getResult().getOutput().getText()))
                .blockLast());
        assertEquals(List.of("partial"), received);
        assertEquals(List.of("glm-5.4"), streamModels);
    }

    @Test
    void springAutoConfigurationWiresFallbackChatModelAndApplicationYmlDefaults() throws Exception {
        YamlPropertySourceLoader yamlLoader = new YamlPropertySourceLoader();
        List<PropertySource<?>> yamlSources = yamlLoader.load(
                "application.yml", new ClassPathResource("application.yml"));
        assertFalse(yamlSources.isEmpty());

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        RestClientAutoConfiguration.class,
                        WebClientAutoConfiguration.class,
                        SpringAiRetryAutoConfiguration.class,
                        ToolCallingAutoConfiguration.class,
                        OpenAiChatAutoConfiguration.class,
                        ChatClientAutoConfiguration.class))
                .withUserConfiguration(ChatModelFallbackConfig.class)
                .withInitializer(ctx -> yamlSources.forEach(ps -> ctx.getEnvironment().getPropertySources().addLast(ps)))
                .withPropertyValues("DASHSCOPE_API_KEY=test-dashscope-key")
                .run(context -> {
                    assertTrue(context.containsBean("openAiChatModel"));
                    assertTrue(context.containsBean("fallbackChatModel"));
                    OpenAiChatModel openAiChatModel = context.getBean(OpenAiChatModel.class);
                    ChatModel primaryChatModel = context.getBean(ChatModel.class);
                    FallbackChatModel fallback = assertInstanceOf(FallbackChatModel.class, primaryChatModel);
                    assertEquals("qwen4-max", openAiChatModel.getDefaultOptions().getModel());
                    assertEquals(FULL_CHAIN, fallback.getModelChain());
                    assertTrue(context.getBean(ChatClient.Builder.class) != null);
                });
    }
}
