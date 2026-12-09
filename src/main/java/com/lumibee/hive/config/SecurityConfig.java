package com.lumibee.hive.config;

import java.util.Arrays;
import java.util.Set;

import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.lumibee.hive.filter.JwtAuthenticationFilter;
import com.lumibee.hive.security.oauth.HttpCookieOAuth2AuthorizationRequestRepository;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;

@Configuration
@EnableWebSecurity
@Log4j2
public class SecurityConfig {

    private static final Set<String> ALLOWED_ORIGINS = Set.of(
            "https://www.hivelumi.com",
            "https://hivelumi.com",
            "https://api.hivelumi.com",
            "http://localhost:3000",
            "http://localhost:8090");

    @Autowired
    private JwtAuthenticationFilter jwtAuthenticationFilter;

    @Autowired
    private OAuth2AuthenticationSuccessHandler oAuth2AuthenticationSuccessHandler;

    @Autowired
    private OAuth2AuthenticationFailureHandler oAuth2AuthenticationFailureHandler;

    @Autowired
    private HttpCookieOAuth2AuthorizationRequestRepository cookieOAuth2AuthorizationRequestRepository;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration authConfig) throws Exception {
        return authConfig.getAuthenticationManager();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOriginPatterns(Arrays.asList(
                "https://www.hivelumi.com",
                "https://hivelumi.com",
                "https://api.hivelumi.com",
                "http://localhost:3000",
                "http://localhost:8090"));
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS", "HEAD", "PATCH"));
        configuration.setAllowedHeaders(Arrays.asList(
                "Authorization", "Content-Type", "X-Requested-With",
                "Accept", "Origin", "Access-Control-Request-Method",
                "Access-Control-Request-Headers", "X-CSRF-TOKEN", "Cache-Control"));
        configuration.setExposedHeaders(Arrays.asList(
                "Authorization", "Content-Type", "X-Total-Count",
                "Access-Control-Allow-Origin", "Access-Control-Allow-Credentials"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {

        http
                .authorizeHttpRequests(authz -> {
                    log.info("配置授权规则...");
                    authz
                            // 0. 允许异步派发（SseEmitter）
                            .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()

                            // 1. CORS 预检请求
                            .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()

                            // 2. 静态资源与基础健康检查
                            .requestMatchers("/", "/css/**", "/js/**", "/img/**", "/favicon.ico").permitAll()
                            .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()

                            // 3. 高敏感管理端与草稿路由（必须在通配 GET 放行之前声明）
                            .requestMatchers("/monitoring/**", "/api/monitoring/**", "/actuator/**").hasRole("ADMIN")
                            .requestMatchers("/article/drafts", "/article/drafts/**", "/articles/drafts", "/articles/drafts/**").authenticated()

                            // 4. 前端公开页面路由与认证接口
                            .requestMatchers("/login", "/login/oauth2", "/login/oauth2/**", "/oauth2/**", "/signup", "/auth/refresh", "/error").permitAll()
                            .requestMatchers("/home", "/articles", "/articles/**",
                                    "/portfolios", "/portfolios/**", "/profile/**", "/about",
                                    "/tags", "/tags/**").permitAll()

                            // 5. 公开只读 API
                            .requestMatchers(HttpMethod.GET, "/home").permitAll()
                            .requestMatchers(HttpMethod.GET, "/search", "/search/**").permitAll()
                            .requestMatchers(HttpMethod.GET, "/tags/**").permitAll()
                            .requestMatchers(HttpMethod.GET, "/articles/**").permitAll()
                            .requestMatchers(HttpMethod.GET, "/article/**").permitAll()
                            .requestMatchers(HttpMethod.GET, "/portfolios").permitAll()
                            .requestMatchers(HttpMethod.GET, "/portfolio/**").permitAll()
                            .requestMatchers(HttpMethod.GET, "/profile/**").permitAll()
                            .requestMatchers(HttpMethod.GET, "/user/current").permitAll()
                            .requestMatchers(HttpMethod.GET, "/comments/**").permitAll()
                            .requestMatchers(HttpMethod.GET, "/uploads/**").permitAll()

                            // 6. Swagger 文档
                            .requestMatchers("/swagger-ui/**", "/swagger-ui.html", "/api-docs/**", "/v3/api-docs/**").permitAll()

                            // 7. 需要认证的业务写操作
                            .requestMatchers("/article/publish", "/article/save-draft").authenticated()
                            .requestMatchers(HttpMethod.PUT, "/article/*/edit").authenticated()
                            .requestMatchers(HttpMethod.DELETE, "/article/delete/*").authenticated()
                            .requestMatchers(HttpMethod.POST, "/article/*/like").authenticated()
                            .requestMatchers(HttpMethod.POST, "/portfolio/**").authenticated()
                            .requestMatchers(HttpMethod.PUT, "/portfolio/**").authenticated()
                            .requestMatchers(HttpMethod.DELETE, "/portfolio/**").authenticated()
                            .requestMatchers(HttpMethod.PUT, "/profile/**").authenticated()
                            .requestMatchers(HttpMethod.POST, "/profile/**").authenticated()
                            .requestMatchers("/favorites/**").authenticated()
                            .requestMatchers(HttpMethod.DELETE, "/comments/*").authenticated()
                            .requestMatchers(HttpMethod.POST, "/comments/**").authenticated()
                            .requestMatchers(HttpMethod.PUT, "/comments/**").authenticated()
                            .requestMatchers("/ai/**").authenticated()
                            .requestMatchers("/messages/**").authenticated()

                            // 8. 其他请求默认需要认证
                            .anyRequest().authenticated();
                })
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .exceptionHandling(exceptions -> exceptions.authenticationEntryPoint(customAuthenticationEntryPoint()))
                .oauth2Login(oauth2 -> {
                    log.info("配置OAuth2登录(无状态签名Cookie)...");
                    oauth2
                            .authorizationEndpoint(config -> config.authorizationRequestRepository(
                                    cookieOAuth2AuthorizationRequestRepository))
                            .successHandler(oAuth2AuthenticationSuccessHandler)
                            .failureHandler(oAuth2AuthenticationFailureHandler);
                })
                .logout(logout -> logout.permitAll())
                .csrf(csrf -> csrf.disable());

        log.info("=== SecurityFilterChain 配置完成 ===");
        return http.build();
    }

    @Bean
    public AuthenticationEntryPoint customAuthenticationEntryPoint() {
        return (request, response, authException) -> {
            String requestURI = request.getRequestURI();
            log.warn("认证失败 - URI: {}, Method: {}, Message: {}",
                    requestURI, request.getMethod(), authException.getMessage());

            if (requestURI.startsWith("/api/")) {
                String origin = request.getHeader("Origin");
                if (origin != null && ALLOWED_ORIGINS.contains(origin)) {
                    response.setHeader("Access-Control-Allow-Origin", origin);
                    response.setHeader("Access-Control-Allow-Credentials", "true");
                    response.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
                    response.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept, Origin");
                }

                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"error\":\"Unauthorized\",\"message\":\"请先登录\"}");
                return;
            }

            String host = request.getServerName();
            String redirectUrl = ("localhost".equals(host) || "127.0.0.1".equals(host))
                    ? "http://localhost:3000/login"
                    : "https://www.hivelumi.com/login";
            response.sendRedirect(redirectUrl);
        };
    }
}
