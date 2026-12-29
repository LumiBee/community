package com.lumibee.hive.config;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.support.NoOpCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.lumibee.hive.cache.TwoLevelCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;

/**
 * Redis 与多级缓存配置类：
 * 1. 构建 L1 Caffeine + L2 Redis 二级缓存管理器，并通过 Redis Pub/Sub 同步跨节点失效
 * 2. 配置分业务粒度的分层随机偏移 TTL 策略，防止缓存雪崩
 * 3. 使用白名单 PolymorphicTypeValidator 收敛多态反序列化类型范围
 */
@Configuration
@EnableCaching
public class RedisConfig {

    @Bean
    @Primary
    public CacheManager cacheManager(
            RedisConnectionFactory factory,
            ObjectProvider<StringRedisTemplate> stringRedisTemplateProvider,
            @Value("${hive.cache.mode:two-level}") String cacheMode) {
        String normalized = cacheMode != null ? cacheMode.trim().toLowerCase() : "two-level";
        if ("none".equals(normalized) || "off".equals(normalized)) {
            return new NoOpCacheManager();
        }
        RedisCacheManager l2CacheManager = buildRedisCacheManager(factory);
        l2CacheManager.afterPropertiesSet();
        if ("redis".equals(normalized) || "l2".equals(normalized)) {
            return l2CacheManager;
        }
        StringRedisTemplate stringRedisTemplate = stringRedisTemplateProvider.getIfAvailable();
        return new TwoLevelCacheManager(l2CacheManager, stringRedisTemplate);
    }

    @Bean
    public RedisMessageListenerContainer cacheInvalidationListenerContainer(
            RedisConnectionFactory factory,
            CacheManager cacheManager) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        if (cacheManager instanceof TwoLevelCacheManager twoLevel) {
            container.addMessageListener(
                    (message, pattern) -> twoLevel.handleRemoteInvalidation(
                            new String(message.getBody(), StandardCharsets.UTF_8)),
                    new ChannelTopic(TwoLevelCacheManager.EVICT_CHANNEL));
        }
        return container;
    }

    private RedisCacheManager buildRedisCacheManager(RedisConnectionFactory factory) {
        StringRedisSerializer stringSerializer = new StringRedisSerializer();
        Jackson2JsonRedisSerializer<Object> jsonSerializer = createJsonSerializer();

        RedisCacheConfiguration defaultConfig = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofHours(1))
                .prefixCacheNameWith("hive::")
                .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(stringSerializer))
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(jsonSerializer));

        return RedisCacheManager.builder(new JitteredRedisCacheWriter(RedisCacheWriter.nonLockingRedisCacheWriter(factory)))
                .cacheDefaults(defaultConfig)
                .withCacheConfiguration("articles::detail",
                        createCacheConfig(Duration.ofHours(2), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::homepage",
                        createCacheConfig(Duration.ofMinutes(30), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::all",
                        createCacheConfig(Duration.ofHours(1), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::tag",
                        createCacheConfig(Duration.ofMinutes(45), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::user::published",
                        createCacheConfig(Duration.ofMinutes(15), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::user::draft",
                        createCacheConfig(Duration.ofMinutes(10), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::search",
                        createCacheConfig(Duration.ofMinutes(5), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::popular",
                        createCacheConfig(Duration.ofMinutes(10), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::featured",
                        createCacheConfig(Duration.ofHours(2), stringSerializer, jsonSerializer))
                .withCacheConfiguration("articles::list::portfolio",
                        createCacheConfig(Duration.ofMinutes(30), stringSerializer, jsonSerializer))
                .withCacheConfiguration("users::profile",
                        createCacheConfig(Duration.ofMinutes(15), stringSerializer, jsonSerializer))
                .withCacheConfiguration("users::follow",
                        createCacheConfig(Duration.ofMinutes(30), stringSerializer, jsonSerializer))
                .withCacheConfiguration("users::count",
                        createCacheConfig(Duration.ofHours(1), stringSerializer, jsonSerializer))
                .withCacheConfiguration("tags::list::all",
                        createCacheConfig(Duration.ofHours(2), stringSerializer, jsonSerializer))
                .withCacheConfiguration("tags::list::article",
                        createCacheConfig(Duration.ofHours(1), stringSerializer, jsonSerializer))
                .withCacheConfiguration("tags::detail",
                        createCacheConfig(Duration.ofHours(1), stringSerializer, jsonSerializer))
                .withCacheConfiguration("tags::list::popular",
                        createCacheConfig(Duration.ofHours(2), stringSerializer, jsonSerializer))
                .withCacheConfiguration("favorites::detail",
                        createCacheConfig(Duration.ofHours(2), stringSerializer, jsonSerializer))
                .withCacheConfiguration("favorites::list::user",
                        createCacheConfig(Duration.ofHours(2), stringSerializer, jsonSerializer))
                .withCacheConfiguration("comments::list::article",
                        createCacheConfig(Duration.ofMinutes(10), stringSerializer, jsonSerializer))
                .withCacheConfiguration("portfolios::detail",
                        createCacheConfig(Duration.ofHours(2), stringSerializer, jsonSerializer))
                .build();
    }

    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory factory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);

        StringRedisSerializer stringSerializer = new StringRedisSerializer();
        Jackson2JsonRedisSerializer<Object> jsonSerializer = createJsonSerializer();

        template.setKeySerializer(stringSerializer);
        template.setHashKeySerializer(stringSerializer);
        template.setValueSerializer(jsonSerializer);
        template.setHashValueSerializer(jsonSerializer);

        template.afterPropertiesSet();
        return template;
    }

    private RedisCacheConfiguration createCacheConfig(
            Duration ttl, StringRedisSerializer stringSerializer, Jackson2JsonRedisSerializer<Object> jsonSerializer) {
        return RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(ttl)
                .prefixCacheNameWith("hive::")
                .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(stringSerializer))
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(jsonSerializer));
    }

    public String getCacheStatistics() {
        return String.format("缓存配置统计: 共配置了%d个二级缓存(L1 Caffeine + L2 Redis)，默认TTL: 1小时，动态随机抖动: ±15%%", 21);
    }

    private Jackson2JsonRedisSerializer<Object> createJsonSerializer() {
        return new Jackson2JsonRedisSerializer<>(createRedisObjectMapper(), Object.class);
    }

    public static ObjectMapper createRedisObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.ANY);
        mapper.registerModule(new JavaTimeModule());

        SimpleModule bigIntModule = new SimpleModule();
        bigIntModule.addSerializer(Long.class, new ToStringSerializer());
        bigIntModule.addSerializer(Long.TYPE, new ToStringSerializer());
        mapper.registerModule(bigIntModule);

        // 仅放行项目域对象与标准基础容器前缀，阻断任意 gadget 类反序列化
        PolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator.builder()
                .allowIfSubType("com.lumibee.hive.")
                .allowIfSubType("com.baomidou.mybatisplus.")
                .allowIfSubType("org.springframework.")
                .allowIfSubType("java.util.")
                .allowIfSubType("java.time.")
                .allowIfSubType("java.lang.")
                .allowIfSubType("java.math.")
                .allowIfSubTypeIsArray()
                .build();
        mapper.activateDefaultTyping(ptv, ObjectMapper.DefaultTyping.NON_FINAL);
        return mapper;
    }
}
