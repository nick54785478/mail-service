package com.example.demo.config.config;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.DeserializationException;

import com.example.demo.iface.exception.GlobalKafkaExceptionHandler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Kafka 消費者與錯誤處理配置類（Kafka Configuration）。
 *
 * <p>
 * 負責統一配置 Spring Kafka Listener Container 的消費確認模式（AckMode）、
 * 指數退避重試策略（Exponential Backoff）以及死信佇列（Dead Letter Topic, DLT）轉發機制。
 * </p>
 *
 * <p>
 * 失敗處理流程：
 * <ol>
 * <li>消費失敗時依指數退避重試（1s → 2s → 4s → 8s，含初次消費共嘗試 5 次）。</li>
 * <li>若為不可重試例外（如參數錯誤、反序列化失敗），立即跳過重試。</li>
 * <li>重試耗盡後觸發 {@link GlobalKafkaExceptionHandler} 並將訊息轉發至 {@code <original-topic>.DLT}。</li>
 * </ol>
 * </p>
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class KafkaConfiguration {

	/**
	 * 全域 Kafka 消費異常處理器（於最終進入 DLT 前紀錄錯誤細節）
	 */
	private final GlobalKafkaExceptionHandler globalKafkaExceptionHandler;

	/**
	 * 單筆訊息最大總嘗試次數（含初次消費 1 次 + 重試 4 次）
	 */
	private static final int MAX_ATTEMPTS = 5;

	/**
	 * 首次重試等待間隔（毫秒）：1 秒
	 */
	private static final long INITIAL_RETRY_INTERVAL = 1000L;

	/**
	 * 指數退避倍數（每次重試間隔加倍：1s → 2s → 4s → 8s）
	 */
	private static final double RETRY_MULTIPLIER = 2.0;

	/**
	 * 單次重試等待間隔上限（毫秒）：30 秒
	 */
	private static final long MAX_RETRY_INTERVAL = 30000L;

	/**
	 * 建立自訂的 Kafka Listener Container Factory。
	 *
	 * <p>
	 * 設定重點：
	 * <ul>
	 * <li>{@link ContainerProperties.AckMode#RECORD}：每成功消費一筆紀錄即提交該筆 Offset，避免批次重放造成大量重複消費。</li>
	 * <li>掛載統一的 {@link DefaultErrorHandler} 處理重試與 DLT 轉發。</li>
	 * </ul>
	 * </p>
	 *
	 * @param consumerFactory   Spring Boot 自動配置的 Kafka ConsumerFactory
	 * @param kafkaErrorHandler 自訂的重試與死信錯誤處理器
	 * @return 配置完成的 {@link ConcurrentKafkaListenerContainerFactory}
	 */
	@Bean
	public ConcurrentKafkaListenerContainerFactory<Object, Object> kafkaListenerContainerFactory(
			ConsumerFactory<Object, Object> consumerFactory, DefaultErrorHandler kafkaErrorHandler) {

		ConcurrentKafkaListenerContainerFactory<Object, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
		factory.setConsumerFactory(consumerFactory);
		factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
		factory.setCommonErrorHandler(kafkaErrorHandler);
		return factory;
	}

	/**
	 * 建立 P3-B 批次事件直連專用之 Pull-based 背壓 Listener Container Factory。
	 *
	 * <p>
	 * 將 {@code max.poll.records} 限制為 {@code 20}，讓 {@code topic.mail.inbound.bulk}
	 * 消費者以平穩速率主動拉取訊息，避免單次拉取過多造成下游 SMTP 過載或 Rebalance。
	 * </p>
	 *
	 * @param consumerFactory   預設 Kafka ConsumerFactory
	 * @param kafkaErrorHandler 自訂的重試與死信錯誤處理器
	 * @return 具備小批次背壓設定的 {@link ConcurrentKafkaListenerContainerFactory}
	 */
	@Bean("bulkInboundKafkaListenerContainerFactory")
	public ConcurrentKafkaListenerContainerFactory<Object, Object> bulkInboundKafkaListenerContainerFactory(
			ConsumerFactory<Object, Object> consumerFactory, DefaultErrorHandler kafkaErrorHandler) {

		Map<String, Object> props = new HashMap<>(consumerFactory.getConfigurationProperties());
		props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 20);

		ConcurrentKafkaListenerContainerFactory<Object, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
		factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(props));
		factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
		factory.setCommonErrorHandler(kafkaErrorHandler);
		return factory;
	}

	/**
	 * 建立全域 Kafka 消費者錯誤處理器（指數退避重試 + DLT 死信轉發）。
	 *
	 * <p>
	 * 當訊息重試達上限或拋出不可重試例外時，由 {@link DeadLetterPublishingRecoverer}
	 * 自動轉發至同分區的 {@code <original-topic>.DLT}，交由 DLT 消費者發出告警通知。
	 * </p>
	 *
	 * @param kafkaTemplate 用於將最終失敗訊息發布至 DLT Topic 的 {@link KafkaTemplate}
	 * @return 配置完成的 {@link DefaultErrorHandler}
	 */
	@Bean
	public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> kafkaTemplate) {

		// 設定指數退避策略：MAX_ATTEMPTS - 1 代表重試次數（不含初次消費）
		ExponentialBackOffWithMaxRetries backoff = new ExponentialBackOffWithMaxRetries(MAX_ATTEMPTS - 1);
		backoff.setInitialInterval(INITIAL_RETRY_INTERVAL);
		backoff.setMultiplier(RETRY_MULTIPLIER);
		backoff.setMaxInterval(MAX_RETRY_INTERVAL);

		// 設定死信恢復器：重試耗盡後將訊息導向 "<原 Topic>.DLT" 的相同分區
		DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate, (eventRecord, ex) -> {

			// 最終失敗處理點：紀錄 DLT 路由日誌並交由全域例外處理器
			log.error("[Kafka DLT] topic={} partition={} offset={} cause={}", eventRecord.topic(), eventRecord.partition(),
					eventRecord.offset(), ex.getMessage());

			globalKafkaExceptionHandler.handle(eventRecord, ex);

			return new TopicPartition(eventRecord.topic() + ".DLT", eventRecord.partition());
		});

		DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backoff);

		// 參數錯誤或反序列化失敗屬於永久性錯誤，重試無意義，直接送進 DLT
		handler.addNotRetryableExceptions(IllegalArgumentException.class, DeserializationException.class);

		// 監聽每次重試事件，方便追蹤重試次數與失敗原因
		handler.setRetryListeners((eventRecord, ex, deliveryAttempt) -> {
			log.warn("[Kafka Retry] attempt={} topic={} partition={} offset={} cause={}", deliveryAttempt,
					eventRecord.topic(), eventRecord.partition(), eventRecord.offset(), ex.getMessage());
		});

		return handler;
	}
}
