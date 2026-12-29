package com.lumibee.hive.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 对话模型自动故障切换配置属性
 */
@Data
@ConfigurationProperties(prefix = "ai.chat.fallback")
public class ChatModelFallbackProperties {

    private boolean enabled = true;

    private List<String> models = new ArrayList<>();

    private Duration quotaCooldown = Duration.ofHours(6);

    private Duration transientCooldown = Duration.ofMinutes(5);
}
