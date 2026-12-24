package com.zhihang.aigateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;

/**
 * Kafka 批量消费容器配置：
 * - 开启 batchListener=true，单次最多拉取 200 条合并为 1 次 JDBC 批量写入
 * - 使用 MANUAL_IMMEDIATE 手动提交 Offset，确保落库成功后才确认消费，防止宕机丢日志
 * - 并发度 3，与 gateway.traces 的 3 个分区一一对应
 */
@Configuration
public class KafkaConsumerConfig {

    @Bean("traceBatchKafkaListenerContainerFactory")
    public ConcurrentKafkaListenerContainerFactory<String, String> traceBatchFactory(
            ConsumerFactory<String, String> consumerFactory) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setBatchListener(true);
        factory.setConcurrency(3);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        return factory;
    }
}
