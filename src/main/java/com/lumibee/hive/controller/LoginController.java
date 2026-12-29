package com.lumibee.hive.controller;

import com.lumibee.hive.model.User;
import com.lumibee.hive.utils.JwtUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

@RestController
@Log4j2
@Tag(name = "登录管理", description = "登录相关的 API 接口")
public class LoginController {

    @Autowired
    private AuthenticationManager authenticationManager;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    @Value("${app.frontend.base-url:http://localhost:3000}")
    private String frontendBaseUrl;

    @Value("${app.cookie.secure:false}")
    private boolean cookieSecure;

    @GetMapping("/login")
    @Operation(summary = "重定向到登录页面", description = "重定向到Vue SPA的登录页面")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "302", description = "重定向到前端登录页面")
    })
    public void redirectToLoginSPA(HttpServletResponse response) throws IOException {
        String base = frontendBaseUrl.endsWith("/")
                ? frontendBaseUrl.substring(0, frontendBaseUrl.length() - 1)
                : frontendBaseUrl;
        response.sendRedirect(base + "/login");
    }

    @PostMapping("/login")
    @Operation(summary = "用户登录", description = "处理用户登录请求")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "登录成功"),
            @ApiResponse(responseCode = "401", description = "登录失败，用户名或密码错误"),
            @ApiResponse(responseCode = "400", description = "请求参数错误")
    })
    public ResponseEntity<?> apiLogin(
            @Parameter(description = "登录请求参数") @RequestBody Map<String, String> loginRequest) {
        String account = loginRequest.get("account");
        String password = loginRequest.get("password");

        if (account == null || account.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(createErrorResponse("用户名不能为空"));
        }
        if (password == null || password.trim().isEmpty()) {
            return ResponseEntity.badRequest().body(createErrorResponse("密码不能为空"));
        }

        try {
            UsernamePasswordAuthenticationToken authToken =
                    new UsernamePasswordAuthenticationToken(account.trim(), password);
            Authentication authentication = authenticationManager.authenticate(authToken);
            SecurityContextHolder.getContext().setAuthentication(authentication);

            User user = (User) authentication.getPrincipal();
            String jwtToken = jwtUtil.generateToken(user.getId(), user.getName());

            Map<String, Object> responseMap = new HashMap<>();
            responseMap.put("success", true);
            responseMap.put("user", user);
            responseMap.put("message", "登录成功");
            responseMap.put("token", jwtToken);
            return ResponseEntity.ok(responseMap);
        } catch (AuthenticationException e) {
            log.warn("登录失败: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(createErrorResponse("用户名或密码错误"));
        } catch (Exception e) {
            log.error("登录过程中发生错误", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(createErrorResponse("登录过程中发生错误，请稍后重试"));
        }
    }

    @PostMapping("/logout")
    @Operation(summary = "登出状态", description = "吊销当前 JWT 并清理 OAuth2 Cookie")
    public ResponseEntity<Map<String, Object>> apiLogout(HttpServletRequest request, HttpServletResponse response) {
        Map<String, Object> responseMap = new HashMap<>();
        try {
            String token = extractToken(request);
            if (StringUtils.hasText(token) && jwtUtil.validateToken(token) && stringRedisTemplate != null) {
                try {
                    String jti = jwtUtil.getJtiFromToken(token);
                    long remainingMs = jwtUtil.getRemainingMillis(token);
                    if (StringUtils.hasText(jti) && remainingMs > 0) {
                        stringRedisTemplate.opsForValue().set(
                                "hive:jwt:blacklist:" + jti, "1", Duration.ofMillis(remainingMs));
                    }
                } catch (Exception e) {
                    log.debug("写入 JWT 黑名单失败: {}", e.getMessage());
                }
            }

            ResponseCookie clearCookie = ResponseCookie.from("jwt_token", "")
                    .httpOnly(true)
                    .secure(cookieSecure || request.isSecure())
                    .sameSite("Lax")
                    .path("/")
                    .maxAge(0)
                    .build();
            response.addHeader(HttpHeaders.SET_COOKIE, clearCookie.toString());

            SecurityContextHolder.clearContext();
            responseMap.put("success", true);
            responseMap.put("message", "登出成功");
            return ResponseEntity.ok(responseMap);
        } catch (Exception e) {
            log.error("登出过程中发生错误", e);
            responseMap.put("success", false);
            responseMap.put("message", "登出过程中发生错误");
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(responseMap);
        }
    }

    private String extractToken(HttpServletRequest request) {
        String bearer = request.getHeader("Authorization");
        if (StringUtils.hasText(bearer) && bearer.startsWith("Bearer ")) {
            return bearer.substring(7);
        }
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if ("jwt_token".equals(cookie.getName())) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }

    private Map<String, Object> createErrorResponse(String message) {
        Map<String, Object> response = new HashMap<>();
        response.put("success", false);
        response.put("message", message);
        return response;
    }
}
