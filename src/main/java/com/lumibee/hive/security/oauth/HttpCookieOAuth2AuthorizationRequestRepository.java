package com.lumibee.hive.security.oauth;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lumibee.hive.config.CookieUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 使用 HMAC-SHA256 签名 JSON Cookie 存储 OAuth2 授权请求，
 * 避免 Java 原生反序列化 (ObjectInputStream) 带来的 RCE 风险。
 */
@Component
@Log4j2
public class HttpCookieOAuth2AuthorizationRequestRepository implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

    public static final String OAUTH2_AUTH_REQUEST_COOKIE_NAME = "OAUTH2_AUTH_REQUEST";
    public static final int COOKIE_EXPIRE_SECONDS = 180;

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final byte[] signingKey;

    public HttpCookieOAuth2AuthorizationRequestRepository(
            @Value("${jwt.secret:default_oauth2_cookie_signing_key_change_in_prod}") String secret) {
        this.signingKey = secret.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        Optional<jakarta.servlet.http.Cookie> cookie = CookieUtils.getCookie(request, OAUTH2_AUTH_REQUEST_COOKIE_NAME);
        if (cookie.isEmpty()) {
            return null;
        }
        return deserialize(cookie.get().getValue());
    }

    @Override
    public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest, HttpServletRequest request, HttpServletResponse response) {
        if (authorizationRequest == null) {
            CookieUtils.deleteCookie(request, response, OAUTH2_AUTH_REQUEST_COOKIE_NAME);
            return;
        }
        String serialized = serialize(authorizationRequest);
        CookieUtils.addCookie(response, OAUTH2_AUTH_REQUEST_COOKIE_NAME, serialized, COOKIE_EXPIRE_SECONDS);
    }

    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request, HttpServletResponse response) {
        OAuth2AuthorizationRequest authRequest = loadAuthorizationRequest(request);
        CookieUtils.deleteCookie(request, response, OAUTH2_AUTH_REQUEST_COOKIE_NAME);
        return authRequest;
    }

    public void removeAuthorizationRequestCookies(HttpServletRequest request, HttpServletResponse response) {
        CookieUtils.deleteCookie(request, response, OAUTH2_AUTH_REQUEST_COOKIE_NAME);
    }

    private String serialize(OAuth2AuthorizationRequest authRequest) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("authorizationUri", authRequest.getAuthorizationUri());
            payload.put("clientId", authRequest.getClientId());
            payload.put("redirectUri", authRequest.getRedirectUri());
            payload.put("scopes", authRequest.getScopes());
            payload.put("state", authRequest.getState());
            payload.put("additionalParameters", authRequest.getAdditionalParameters());
            payload.put("authorizationRequestUri", authRequest.getAuthorizationRequestUri());
            payload.put("attributes", authRequest.getAttributes());
            payload.put("exp", System.currentTimeMillis() + COOKIE_EXPIRE_SECONDS * 1000L);

            byte[] jsonBytes = objectMapper.writeValueAsBytes(payload);
            String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(jsonBytes);
            String signature = sign(encodedPayload);
            return encodedPayload + "." + signature;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize OAuth2AuthorizationRequest", e);
        }
    }

    @SuppressWarnings("unchecked")
    private OAuth2AuthorizationRequest deserialize(String value) {
        if (value == null || !value.contains(".")) {
            return null;
        }
        try {
            String[] parts = value.split("\\.", 2);
            String encodedPayload = parts[0];
            String providedSig = parts[1];
            String expectedSig = sign(encodedPayload);
            if (!MessageDigest.isEqual(
                    providedSig.getBytes(StandardCharsets.UTF_8),
                    expectedSig.getBytes(StandardCharsets.UTF_8))) {
                log.warn("Invalid OAuth2 authorization request cookie signature");
                return null;
            }

            byte[] jsonBytes = Base64.getUrlDecoder().decode(encodedPayload);
            Map<String, Object> data = objectMapper.readValue(jsonBytes, new TypeReference<>() {});

            Object expObj = data.get("exp");
            if (expObj instanceof Number expNum && expNum.longValue() < System.currentTimeMillis()) {
                log.warn("OAuth2 authorization request cookie expired");
                return null;
            }

            OAuth2AuthorizationRequest.Builder builder = OAuth2AuthorizationRequest.authorizationCode()
                    .authorizationUri((String) data.get("authorizationUri"))
                    .clientId((String) data.get("clientId"))
                    .redirectUri((String) data.get("redirectUri"))
                    .state((String) data.get("state"))
                    .authorizationRequestUri((String) data.get("authorizationRequestUri"));

            Object scopesObj = data.get("scopes");
            if (scopesObj instanceof Collection<?> col) {
                Set<String> scopes = new LinkedHashSet<>();
                for (Object item : col) {
                    if (item != null) scopes.add(item.toString());
                }
                builder.scopes(scopes);
            }
            Object additionalParams = data.get("additionalParameters");
            if (additionalParams instanceof Map<?, ?> map) {
                builder.additionalParameters((Map<String, Object>) map);
            }
            Object attributes = data.get("attributes");
            if (attributes instanceof Map<?, ?> map) {
                builder.attributes(attrs -> attrs.putAll((Map<String, Object>) map));
            }
            return builder.build();
        } catch (Exception e) {
            log.warn("Failed to deserialize OAuth2 authorization request cookie: {}", e.getMessage());
            return null;
        }
    }

    private String sign(String data) throws Exception {
        Mac mac = Mac.getInstance(HMAC_ALGORITHM);
        mac.init(new SecretKeySpec(signingKey, HMAC_ALGORITHM));
        byte[] sigBytes = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sigBytes);
    }
}
