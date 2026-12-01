package com.lumibee.hive.security.oauth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

class HttpCookieOAuth2AuthorizationRequestRepositoryTest {

    private final HttpCookieOAuth2AuthorizationRequestRepository repository =
            new HttpCookieOAuth2AuthorizationRequestRepository("unit-test-hmac-secret-key-at-least-32-bytes");

    @Test
    void saveAndLoadShouldRoundTripSignedJsonCookie() {
        OAuth2AuthorizationRequest authRequest = OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://github.com/login/oauth/authorize")
                .clientId("client-1")
                .redirectUri("http://localhost:8090/api/login/oauth2/code/github")
                .state("state-123")
                .scope("read:user")
                .build();

        MockHttpServletResponse saveResponse = new MockHttpServletResponse();
        repository.saveAuthorizationRequest(authRequest, new MockHttpServletRequest(), saveResponse);
        Cookie savedCookie = saveResponse.getCookie(HttpCookieOAuth2AuthorizationRequestRepository.OAUTH2_AUTH_REQUEST_COOKIE_NAME);
        assertNotNull(savedCookie);

        MockHttpServletRequest loadRequest = new MockHttpServletRequest();
        loadRequest.setCookies(savedCookie);

        OAuth2AuthorizationRequest loaded = repository.loadAuthorizationRequest(loadRequest);
        assertNotNull(loaded);
        assertEquals("client-1", loaded.getClientId());
        assertEquals("state-123", loaded.getState());
    }

    @Test
    void tamperedOrLegacyJavaSerializedCookieShouldBeRejected() {
        MockHttpServletRequest tamperedRequest = new MockHttpServletRequest();
        tamperedRequest.setCookies(new Cookie(
                HttpCookieOAuth2AuthorizationRequestRepository.OAUTH2_AUTH_REQUEST_COOKIE_NAME,
                "rO0ABXNyABFqYXZhLnV0aWwuSGFzaE1hcA==.invalidSig"));

        assertNull(repository.loadAuthorizationRequest(tamperedRequest));
    }
}
