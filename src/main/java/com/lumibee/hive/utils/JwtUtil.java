package com.lumibee.hive.utils;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.Cookie;
import lombok.extern.log4j.Log4j2;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * JWT工具类
 */
@Component
@Log4j2
public class JwtUtil {
    
    @Value("${jwt.secret}")
    private String jwtSecret;
    
    @Value("${jwt.expiration}")
    private long jwtExpiration;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private Environment environment;

    @PostConstruct
    void validateSecret() {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            throw new IllegalStateException("jwt.secret 未配置");
        }
        int len = jwtSecret.getBytes(StandardCharsets.UTF_8).length;
        boolean isProd = environment != null && environment.acceptsProfiles(Profiles.of("prod"));
        if (len < 64) {
            if (isProd) {
                throw new IllegalStateException("生产环境 jwt.secret 长度必须不少于 64 字节以满足 HS512 要求");
            }
            log.warn("当前 jwt.secret 长度为 {} 字节（低于 HS512 推荐的 64 字节），请在生产环境使用强随机密钥", len);
        }
        if (isProd && jwtSecret.contains("change_this")) {
            throw new IllegalStateException("生产环境禁止使用默认占位 jwt.secret");
        }
    }
    
    public String generateToken(Long userId, String username) {
        Map<String, Object> claims = new HashMap<>();
        // 以字符串写入 userId，避免浏览器 JSON.parse 对 64 位雪花 ID 产生精度截断
        claims.put("userId", String.valueOf(userId));
        claims.put("username", username);
        claims.put("jti", UUID.randomUUID().toString());
        return createToken(claims, String.valueOf(userId));
    }
    
    /**
     * 创建Token
     */
    private String createToken(Map<String, Object> claims, String subject) {
        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + jwtExpiration);
        
        return Jwts.builder()
                .setClaims(claims)
                .setSubject(subject)
                .setIssuedAt(now)
                .setExpiration(expiryDate)
                .signWith(getSigningKey(), SignatureAlgorithm.HS512)
                .compact();
    }
    
    /**
     * 从Token中获取用户ID
     */
    public Long getUserIdFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return Long.parseLong(claims.getSubject());
    }
    
    /**
     * 从Token中获取用户名
     */
    public String getUsernameFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims.get("username", String.class);
    }
    
    /**
     * 验证Token是否有效
     */
    public boolean validateToken(String token) {
        try {
            Claims claims = getClaimsFromToken(token);
            return !isTokenExpired(claims);
        } catch (Exception e) {
            return false;
        }
    }
    
    /**
     * 检查Token是否过期
     */
    private boolean isTokenExpired(Claims claims) {
        Date expiration = claims.getExpiration();
        return expiration.before(new Date());
    }
    
    /**
     * 从Token中获取Claims
     */
    private Claims getClaimsFromToken(String token) {
        return Jwts.parserBuilder()
                .setSigningKey(getSigningKey())
                .build()
                .parseClaimsJws(token)
                .getBody();
    }
    
    /**
     * 获取签名密钥
     */
    private Key getSigningKey() {
        byte[] keyBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        return Keys.hmacShaKeyFor(keyBytes);
    }
    
    public String getJtiFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        String id = claims.getId();
        if (id != null && !id.isBlank()) {
            return id;
        }
        Object claim = claims.get("jti");
        return claim != null ? String.valueOf(claim) : null;
    }

    public long getRemainingMillis(String token) {
        Date exp = getExpirationDateFromToken(token);
        return Math.max(0L, exp.getTime() - System.currentTimeMillis());
    }

    /**
     * 获取Token过期时间
     */
    public Date getExpirationDateFromToken(String token) {
        Claims claims = getClaimsFromToken(token);
        return claims.getExpiration();
    }
}
