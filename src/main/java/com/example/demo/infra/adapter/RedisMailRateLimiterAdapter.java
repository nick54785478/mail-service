package com.example.demo.infra.adapter;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.MailRateLimiterPort;
import com.example.demo.application.shared.exception.MailRateLimitExceededException;
import com.example.demo.application.shared.vo.RateLimitDimension;
import com.example.demo.config.properties.MailRateLimitProperties;
import com.example.demo.config.properties.MailRateLimitProperties.LimitRule;

import lombok.extern.slf4j.Slf4j;

/**
 * {@link MailRateLimiterPort} 的 Redis + 原子 Lua Script 分散式限流適配器實作。
 *
 * <p>
 * 透過單次原子 Lua 腳本執行 {@code INCR}、{@code EXPIRE} 與 {@code TTL}，確保多節點水平擴展下的限流精準度，
 * 同時防護「來源系統配額（支援 {@code MAIL_CLIENT_CONFIG} 客製覆寫）」與「單一收件人防刷」，
 * 並在觸發限流時回傳精確的剩餘冷卻秒數供 API 填入 {@code Retry-After} Header。
 * </p>
 */
@Slf4j
@Component
class RedisMailRateLimiterAdapter implements MailRateLimiterPort {

	/**
	 * 來源系統限流 Redis Key 前綴
	 */
	private static final String CLIENT_KEY_PREFIX = "mail:rate-limit:client:";

	/**
	 * 單一收件人防刷限流 Redis Key 前綴
	 */
	private static final String RECIPIENT_KEY_PREFIX = "mail:rate-limit:rcpt:";

	/**
	 * 原子限流 Lua Script：
	 * <ul>
	 * <li>{@code KEYS[1]}：限流鍵</li>
	 * <li>{@code ARGV[1]}：時間視窗內最大請求數</li>
	 * <li>{@code ARGV[2]}：時間視窗秒數（TTL）</li>
	 * <li>回傳值：{@code {allowed (1=允許, 0=拒絕), retryAfterSeconds, remaining}}</li>
	 * </ul>
	 */
	private static final String RATE_LIMIT_LUA =
			"local maxReq = tonumber(ARGV[1]) " +
			"local window = tonumber(ARGV[2]) " +
			"local current = redis.call('INCR', KEYS[1]) " +
			"if current == 1 then " +
			"    redis.call('EXPIRE', KEYS[1], window) " +
			"end " +
			"if current > maxReq then " +
			"    local ttl = redis.call('TTL', KEYS[1]) " +
			"    if ttl < 0 then ttl = window end " +
			"    return {0, ttl, 0} " +
			"end " +
			"return {1, 0, maxReq - current}";

	/**
	 * Redis 字串操作模板
	 */
	private final StringRedisTemplate stringRedisTemplate;

	/**
	 * 郵件限流設定屬性（總開關、Fail-Open 策略與全域預設配額）
	 */
	private final MailRateLimitProperties properties;

	/**
	 * 預編譯之 Redis 原子限流腳本物件
	 */
	private final DefaultRedisScript<List> rateLimitScript;

	/**
	 * 建構子：初始化 Redis 模板、限流設定與原子 Lua Script。
	 *
	 * @param stringRedisTemplate Redis 字串操作模板
	 * @param properties          限流設定屬性
	 */
	public RedisMailRateLimiterAdapter(StringRedisTemplate stringRedisTemplate, MailRateLimitProperties properties) {
		this.stringRedisTemplate = stringRedisTemplate;
		this.properties = properties;
		this.rateLimitScript = new DefaultRedisScript<>();
		this.rateLimitScript.setScriptText(RATE_LIMIT_LUA);
		this.rateLimitScript.setResultType(List.class);
	}

	/**
	 * 依序檢核來源系統配額與收件人防刷配額（短路機制：若來源系統已超限，不再消耗收件人配額）。
	 *
	 * @param clientId                  來源系統識別碼（空白時預設為 {@code "default"}）
	 * @param recipientEmail            收件人 Email（自動轉小寫正規化）
	 * @param customClientMaxRequests   該系統專屬最大請求數（{@code null} 則回退全域預設）
	 * @param customClientWindowSeconds 該系統專屬視窗秒數（{@code null} 則回退全域預設）
	 * @throws MailRateLimitExceededException 當任一維度超限，或在 Fail-Close 模式下 Redis 異常時拋出
	 */
	@Override
	public void checkAndAcquire(String clientId, String recipientEmail,
			Integer customClientMaxRequests, Long customClientWindowSeconds) {
		if (!properties.isEnabled()) {
			return;
		}

		String normalizedClient = (clientId == null || clientId.isBlank()) ? "default" : clientId.trim();
		LimitRule effectiveClientRule = resolveClientRule(customClientMaxRequests, customClientWindowSeconds);
		if (effectiveClientRule != null && effectiveClientRule.getMaxRequests() > 0) {
			acquireOrThrow(
					RateLimitDimension.CLIENT_QUOTA,
					CLIENT_KEY_PREFIX + normalizedClient,
					effectiveClientRule,
					"來源系統 [" + normalizedClient + "] 發信請求過於頻繁，請稍後再試"
			);
		}

		if (recipientEmail != null && !recipientEmail.isBlank()) {
			String normalizedEmail = recipientEmail.trim().toLowerCase(Locale.ROOT);
			LimitRule recipientRule = properties.getRecipient();
			if (recipientRule != null && recipientRule.getMaxRequests() > 0) {
				acquireOrThrow(
						RateLimitDimension.RECIPIENT_FLOOD,
						RECIPIENT_KEY_PREFIX + normalizedEmail,
						recipientRule,
						"收件人 [" + normalizedEmail + "] 短時間內發信次數已達上限，請稍後再試"
				);
			}
		}
	}

	/**
	 * 合併上游系統專屬限流配額與全域預設規則。
	 *
	 * @param customMax    專屬最大請求數（可為 {@code null}）
	 * @param customWindow 專屬時間視窗秒數（可為 {@code null}）
	 * @return 實際生效的 {@link LimitRule}
	 */
	private LimitRule resolveClientRule(Integer customMax, Long customWindow) {
		LimitRule defaultRule = properties.getClient();
		int maxRequests = customMax != null ? customMax : (defaultRule != null ? defaultRule.getMaxRequests() : 0);
		long windowSeconds = customWindow != null ? customWindow : (defaultRule != null ? defaultRule.getWindowSeconds() : 60L);
		return new LimitRule(maxRequests, windowSeconds);
	}

	/**
	 * 對指定 Redis Key 執行原子 Lua 限流腳本，超限時拋出 {@link MailRateLimitExceededException}。
	 *
	 * @param dimension    限流維度（決定語意錯誤碼）
	 * @param key          Redis 限流鍵
	 * @param rule         限流規則（最大請求數與視窗秒數）
	 * @param errorMessage 超限時回傳之錯誤說明
	 */
	private void acquireOrThrow(RateLimitDimension dimension, String key, LimitRule rule, String errorMessage) {
		List<?> result;
		try {
			result = stringRedisTemplate.execute(
					rateLimitScript,
					Collections.singletonList(key),
					String.valueOf(rule.getMaxRequests()),
					String.valueOf(rule.getWindowSeconds())
			);
		} catch (Exception ex) {
			if (properties.isFailOpen()) {
				log.warn("[RateLimit] Redis 連線異常，採 Fail-Open 策略放行。key={}", key, ex);
				return;
			}
			log.error("[RateLimit] Redis 連線異常，採 Fail-Close 策略拒絕請求。key={}", key, ex);
			throw new MailRateLimitExceededException(
					RateLimitDimension.SERVICE_UNAVAILABLE,
					"限流服務暫時不可用，請稍後再試",
					rule.getMaxRequests(),
					0L,
					rule.getWindowSeconds());
		}

		if (result == null || result.size() < 2) {
			return;
		}

		long allowed = ((Number) result.get(0)).longValue();
		long retryAfter = ((Number) result.get(1)).longValue();
		long remaining = result.size() >= 3 ? ((Number) result.get(2)).longValue() : 0L;
		if (allowed == 0L) {
			log.warn("[RateLimit] 觸發限流拒絕：code={}, key={}, maxRequests={}, window={}s, retryAfter={}s",
					dimension.getErrorCode(), key, rule.getMaxRequests(), rule.getWindowSeconds(), retryAfter);
			throw new MailRateLimitExceededException(
					dimension, errorMessage, rule.getMaxRequests(), remaining, Math.max(retryAfter, 1L));
		}
	}
}
