package com.lumibee.hive.iot;

import lombok.extern.log4j.Log4j2;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.UUID;

/**
 * 仅在显式开启 iot.mqtt.enabled=true 时连接外部 MQTT Broker；
 * 默认关闭以保证无 Broker 的开发/测试环境零阻塞启动并自动使用仿真模式。
 */
@Configuration
@ConditionalOnProperty(name = "iot.mqtt.enabled", havingValue = "true")
@Log4j2
public class IotMqttConfig {

    @Bean(destroyMethod = "disconnectForcibly")
    public MqttClient iotMqttClient(
            @Value("${iot.mqtt.broker-url:tcp://127.0.0.1:1883}") String brokerUrl,
            @Value("${iot.mqtt.client-id:hivelumi-cloud-}") String clientIdPrefix,
            @Value("${iot.mqtt.username:}") String username,
            @Value("${iot.mqtt.password:}") String password) throws Exception {
        String clientId = clientIdPrefix + UUID.randomUUID().toString().substring(0, 8);
        MqttClient client = new MqttClient(brokerUrl, clientId, new MemoryPersistence());
        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setAutomaticReconnect(true);
        opts.setCleanSession(false);
        opts.setKeepAliveInterval(60);
        opts.setConnectionTimeout(5);
        if (username != null && !username.isBlank()) {
            opts.setUserName(username);
        }
        if (password != null && !password.isBlank()) {
            opts.setPassword(password.toCharArray());
        }
        try {
            client.connect(opts);
            log.info("MQTT 遥测网关已连接 Broker: {}", brokerUrl);
        } catch (Exception e) {
            log.warn("连接 MQTT Broker 失败（将等待自动重连）: {}", e.getMessage());
        }
        return client;
    }
}
