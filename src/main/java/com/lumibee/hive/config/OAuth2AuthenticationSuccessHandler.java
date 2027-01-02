package com.lumibee.hive.config;

import com.lumibee.hive.model.User;
import com.lumibee.hive.security.oauth.HttpCookieOAuth2AuthorizationRequestRepository;
import com.lumibee.hive.service.UserService;
import com.lumibee.hive.utils.JwtUtil;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
@Log4j2
public class OAuth2AuthenticationSuccessHandler extends SimpleUrlAuthenticationSuccessHandler {

    @Autowired
    private UserService userService;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private HttpCookieOAuth2AuthorizationRequestRepository authRequestRepository;

    @Value("${app.frontend.base-url:http://localhost:3000}")
    private String frontendBaseUrl;

    @Value("${app.cookie.secure:false}")
    private boolean cookieSecure;

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException, ServletException {
        OAuth2User oauth2User = (OAuth2User) authentication.getPrincipal();
        String registrationId = null;
        if (authentication instanceof org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken token) {
            registrationId = token.getAuthorizedClientRegistrationId();
        }
        boolean isGoogle = "google".equalsIgnoreCase(registrationId);
        String providerId = (isGoogle ? "google_" : "") + oauth2User.getName();
        String login = oauth2User.getAttribute("login");
        String displayName = oauth2User.getAttribute("name");
        String effectiveName = (displayName != null && !displayName.isBlank())
                ? displayName.trim()
                : (login != null && !login.isBlank() ? login.trim() : (isGoogle ? "google_" : "github_") + oauth2User.getName());
        String email = oauth2User.getAttribute("email");
        String avatarUrl = oauth2User.getAttribute(isGoogle ? "picture" : "avatar_url");

        User user = userService.findOrCreateUser(providerId, effectiveName, email, avatarUrl);
        log.info("OAuth2 登录成功，userId={}, username={}", user.getId(), user.getName());

        String token = jwtUtil.generateToken(user.getId(), user.getName());
        long expiresInSec = Math.max(0L, jwtUtil.getRemainingMillis(token) / 1000L);
        ResponseCookie jwtCookie = ResponseCookie.from("jwt_token", token)
                .httpOnly(true)
                .secure(cookieSecure || request.isSecure())
                .sameSite("Lax")
                .path("/")
                .maxAge(expiresInSec)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, jwtCookie.toString());

        String base = stripTrailingSlash(frontendBaseUrl);
        // 使用 Fragment 传递避免令牌写入服务端日志与 Referer
        String redirectUrl = base + "/callback#token=" + token;
        try {
            authRequestRepository.removeAuthorizationRequestCookies(request, response);
        } catch (Exception ignored) {
        }
        getRedirectStrategy().sendRedirect(request, response, redirectUrl);
    }

    private String stripTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            return "http://localhost:3000";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
