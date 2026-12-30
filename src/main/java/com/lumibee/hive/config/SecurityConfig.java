package com.lumibee.hive.config;

import com.lumibee.hive.filter.JwtAuthenticationFilter;
import com.lumibee.hive.security.oauth.HttpCookieOAuth2AuthorizationRequestRepository;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@Log4j2
public class SecurityConfig {

    @Value("${app.cors.allowed-origins:https://www.hivelumi.com,https://hivelumi.com,https://api.hivelumi.com,http://localhost:3000,http://localhost:8090,http://127.0.0.1:3000,http://127.0.0.1:8090}")
    private String allowedOriginsRaw;

    @Value("${app.frontend.base-url:http://localhost:3000}")
    private String frontendBaseUrl;

    @Autowired
    private JwtAuthenticationFilter jwtAuthenticationFilter;

    @Autowired
    private OAuth2AuthenticationSuccessHandler oAuth2AuthenticationSuccessHandler;

    @Autowired
    private OAuth2AuthenticationFailureHandler oAuth2AuthenticationFailureHandler;

    @Autowired
    private HttpCookieOAuth2AuthorizationRequestRepository cookieOAuth2AuthorizationRequestRepository;

    private List<String> getAllowedOrigins() {
        return Arrays.stream(allowedOriginsRaw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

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
        configuration.setAllowedOriginPatterns(getAllowedOrigins());
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS", "HEAD", "PATCH"));
        configuration.setAllowedHeaders(Arrays.asList(
                "Authorization", "Content-Type", "X-Requested-With",
                "Accept", "Origin", "Access-Control-Request-Method",
                "Access-Control-Request-Headers", "X-CSRF-TOKEN", "Cache-Control", "X-Api-Envelope"));
        configuration.setExposedHeaders(Arrays.asList(
                "Authorization", "Content-Type", "X-Total-Count", "X-Api-Envelope"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .authorizeHttpRequests(authz -> authz
                        .dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()

                        // 静态资源与基础健康检查
                        .requestMatchers("/", "/css/**", "/js/**", "/img/**", "/favicon.ico").permitAll()
                        .requestMatchers(HttpMethod.GET, "/sitemap.xml").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()

                        // 高敏感管理端、评测与草稿路由
                        .requestMatchers("/monitoring/**", "/api/monitoring/**", "/actuator/**", "/druid/**").hasRole("ADMIN")
                        .requestMatchers("/ai/rag/evaluate", "/ai/rag/evaluate/**", "/ai/rag/metrics").hasRole("ADMIN")
                        .requestMatchers("/article/drafts", "/article/drafts/**", "/articles/drafts", "/articles/drafts/**").authenticated()
                        .requestMatchers("/publish", "/user/profile", "/update-cover").authenticated()

                        // 认证与错误路由
                        .requestMatchers("/login", "/login/oauth2", "/login/oauth2/**", "/oauth2/**", "/signup", "/error").permitAll()

                        // 显式只读公开 API（限定 GET，避免遮蔽写接口）
                        .requestMatchers(HttpMethod.GET, "/home").permitAll()
                        .requestMatchers(HttpMethod.GET, "/search", "/search/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/tags", "/tags/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/articles", "/articles/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/article/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/portfolios", "/portfolios/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/portfolio/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/profile/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/comments/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/uploads/**").permitAll()

                        // Swagger 文档
                        .requestMatchers("/swagger-ui/**", "/swagger-ui.html", "/api-docs/**", "/v3/api-docs/**").permitAll()

                        // 业务写接口与受保护模块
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
                        .requestMatchers("/iot/**").authenticated()
                        .requestMatchers("/messages/**").authenticated()
                        .anyRequest().authenticated()
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .exceptionHandling(exceptions -> exceptions.authenticationEntryPoint(customAuthenticationEntryPoint()))
                .oauth2Login(oauth2 -> oauth2
                        .authorizationEndpoint(config -> config.authorizationRequestRepository(
                                cookieOAuth2AuthorizationRequestRepository))
                        .successHandler(oAuth2AuthenticationSuccessHandler)
                        .failureHandler(oAuth2AuthenticationFailureHandler))
                .logout(logout -> logout.permitAll())
                .csrf(csrf -> csrf.disable());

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
                Set<String> allowed = Set.copyOf(getAllowedOrigins());
                if (origin != null && allowed.contains(origin)) {
                    response.setHeader("Access-Control-Allow-Origin", origin);
                    response.setHeader("Access-Control-Allow-Credentials", "true");
                    response.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
                    response.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept, Origin");
                }
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"error\":\"Unauthorized\",\"message\":\"请先登录\",\"success\":false}");
                return;
            }

            String base = frontendBaseUrl.endsWith("/")
                    ? frontendBaseUrl.substring(0, frontendBaseUrl.length() - 1)
                    : frontendBaseUrl;
            response.sendRedirect(base + "/login");
        };
    }
}
