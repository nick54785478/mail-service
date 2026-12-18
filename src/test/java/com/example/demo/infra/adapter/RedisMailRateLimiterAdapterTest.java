package com.example.demo.infra.adapter;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import com.example.demo.application.shared.exception.MailRateLimitExceededException;
import com.example.demo.application.shared.vo.RateLimitDimension;
import com.example.demo.config.properties.MailRateLimitProperties;

/**
 * {@link RedisMailRateLimiterAdapter} 單元測試。
 */
class RedisMailRateLimiterAdapterTest {

	private StringRedisTemplate redisTemplate;
	private MailRateLimitProperties properties;
	private RedisMailRateLimiterAdapter adapter;

	@BeforeEach
	void setUp() {
		redisTemplate = mock(StringRedisTemplate.class);
		properties = new MailRateLimitProperties();
		properties.setEnabled(true);
		properties.setFailOpen(true);
		properties.setClient(new MailRateLimitProperties.LimitRule(100, 60));
		properties.setRecipient(new MailRateLimitProperties.LimitRule(5, 60));
		adapter = new RedisMailRateLimiterAdapter(redisTemplate, properties);
	}

	/**
	 * Feature: Redis 分散式入口限流
	 * Scenario: 來源系統與收件人皆在配額內
	 *   Given 限流已啟用且 Redis 回傳 client 與 recipient 皆未超限
	 *   When 呼叫 checkAndAcquire("order-service", "User@Example.com")
	 *   Then 應正常放行且自動將 Email 正規化為小寫查詢
	 */
	@Test
	void shouldAllowWhenBothClientAndRecipientWithinLimit() {
		when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any()))
				.thenReturn(List.of(1L, 0L, 99L));

		assertDoesNotThrow(() -> adapter.checkAndAcquire("order-service", "User@Example.com"));

		verify(redisTemplate).execute(any(RedisScript.class),
				eq(Collections.singletonList("mail:rate-limit:client:order-service")), eq("100"), eq("60"));
		verify(redisTemplate).execute(any(RedisScript.class),
				eq(Collections.singletonList("mail:rate-limit:rcpt:user@example.com")), eq("5"), eq("60"));
	}

	/**
	 * Feature: Redis 分散式入口限流
	 * Scenario: 來源系統配額超限時立即拒絕並回傳 429-CLIENT-QUOTA
	 *   Given Redis 回傳 "order-service" 已達配額上限且剩餘 TTL 為 42 秒
	 *   When 呼叫 checkAndAcquire("order-service", "user@example.com")
	 *   Then 應拋出 MailRateLimitExceededException(code="429-CLIENT-QUOTA", limit=100, remaining=0, retryAfter=42)
	 */
	@Test
	void shouldThrowWhenClientQuotaExceeded() {
		when(redisTemplate.execute(any(RedisScript.class),
				eq(Collections.singletonList("mail:rate-limit:client:order-service")), eq("100"), eq("60")))
				.thenReturn(List.of(0L, 42L, 0L));

		MailRateLimitExceededException ex = assertThrows(MailRateLimitExceededException.class,
				() -> adapter.checkAndAcquire("order-service", "user@example.com"));

		assertEquals(RateLimitDimension.CLIENT_QUOTA, ex.getDimension());
		assertEquals("429-CLIENT-QUOTA", ex.getErrorCode());
		assertEquals(100, ex.getLimit());
		assertEquals(0L, ex.getRemaining());
		assertEquals(42L, ex.getRetryAfterSeconds());
		verify(redisTemplate, times(1)).execute(any(RedisScript.class), anyList(), any(), any());
	}

	/**
	 * Feature: Redis 分散式入口限流
	 * Scenario: 單一收件人短時間內防刷超限並回傳 429-RECIPIENT-FLOOD
	 *   Given 來源系統配額通過，但收件人 "user@example.com" 已超限且剩餘 TTL 為 18 秒
	 *   When 呼叫 checkAndAcquire(null, "USER@example.com")
	 *   Then 應拋出 MailRateLimitExceededException(code="429-RECIPIENT-FLOOD", limit=5, remaining=0, retryAfter=18)
	 */
	@Test
	void shouldThrowWhenRecipientQuotaExceeded() {
		when(redisTemplate.execute(any(RedisScript.class),
				eq(Collections.singletonList("mail:rate-limit:client:default")), eq("100"), eq("60")))
				.thenReturn(List.of(1L, 0L, 99L));
		when(redisTemplate.execute(any(RedisScript.class),
				eq(Collections.singletonList("mail:rate-limit:rcpt:user@example.com")), eq("5"), eq("60")))
				.thenReturn(List.of(0L, 18L, 0L));

		MailRateLimitExceededException ex = assertThrows(MailRateLimitExceededException.class,
				() -> adapter.checkAndAcquire(null, "USER@example.com"));

		assertEquals(RateLimitDimension.RECIPIENT_FLOOD, ex.getDimension());
		assertEquals("429-RECIPIENT-FLOOD", ex.getErrorCode());
		assertEquals(5, ex.getLimit());
		assertEquals(0L, ex.getRemaining());
		assertEquals(18L, ex.getRetryAfterSeconds());
	}

	/**
	 * Feature: Redis 分散式入口限流
	 * Scenario: 停用限流開關時略過檢核
	 *   Given mail.rate-limit.enabled 設為 false
	 *   When 呼叫 checkAndAcquire
	 *   Then 應直接放行且完全不呼叫 Redis
	 */
	@Test
	void shouldSkipWhenDisabled() {
		properties.setEnabled(false);

		assertDoesNotThrow(() -> adapter.checkAndAcquire("order-service", "user@example.com"));

		verify(redisTemplate, never()).execute(any(RedisScript.class), anyList(), any(), any());
	}

	/**
	 * Feature: Redis 分散式入口限流容錯
	 * Scenario: Redis 連線異常且啟用 Fail-Open
	 *   Given mail.rate-limit.fail-open 設為 true 且 Redis 拋出連線例外
	 *   When 呼叫 checkAndAcquire
	 *   Then 應放行請求避免 Redis 故障阻斷核心寄信服務
	 */
	@Test
	void shouldFailOpenWhenRedisDownAndFailOpenEnabled() {
		properties.setFailOpen(true);
		when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any()))
				.thenThrow(new RedisConnectionFailureException("Redis down"));

		assertDoesNotThrow(() -> adapter.checkAndAcquire("order-service", "user@example.com"));
	}

	/**
	 * Feature: Redis 分散式入口限流容錯
	 * Scenario: Redis 連線異常且採用 Fail-Close
	 *   Given mail.rate-limit.fail-open 設為 false 且 Redis 拋出連線例外
	 *   When 呼叫 checkAndAcquire
	 *   Then 應拋出 MailRateLimitExceededException 保護下游
	 */
	@Test
	void shouldFailCloseWhenRedisDownAndFailOpenDisabled() {
		properties.setFailOpen(false);
		when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any()))
				.thenThrow(new RedisConnectionFailureException("Redis down"));

		MailRateLimitExceededException ex = assertThrows(MailRateLimitExceededException.class,
				() -> adapter.checkAndAcquire("order-service", "user@example.com"));

		assertEquals(RateLimitDimension.SERVICE_UNAVAILABLE, ex.getDimension());
		assertEquals("429-RATE-LIMITER-UNAVAILABLE", ex.getErrorCode());
		assertEquals(60L, ex.getRetryAfterSeconds());
	}
}
