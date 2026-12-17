package com.example.demo.infra.adapter;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.MailClientPolicyResolverPort;
import com.example.demo.application.shared.dto.MailClientAuthPolicy;
import com.example.demo.config.properties.MailClientPolicyProperties;
import com.example.demo.infra.persistence.client.entity.MailClientConfigEntity;
import com.example.demo.infra.persistence.client.repository.MailClientConfigRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link MailClientPolicyResolverPort} 的 Redis Cache-Aside + JPA 適配器實作。
 *
 * <p>
 * 設計重點：
 * <ul>
 * <li>優先查詢 Redis（Key：{@code mail:client-policy:{appId}}），避免高併發寄信直接衝擊 MySQL。</li>
 * <li>查無紀錄時寫入短 TTL 的防穿透標記（{@code __NOT_FOUND__}），防禦惡意隨機 {@code X-App-Id} 攻擊。</li>
 * <li>回填快取時附加 0~5 秒隨機 Jitter，避免大量快取同時過期造成雪崩。</li>
 * <li>Redis 短暫異常時自動降級回查 MySQL，確保治理策略持續可用。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class CachedMailClientPolicyResolverAdapter implements MailClientPolicyResolverPort {

	/**
	 * 資料庫查無紀錄時寫入 Redis 的防穿透哨兵值
	 */
	private static final String NOT_FOUND_SENTINEL = "__NOT_FOUND__";

	/**
	 * 上游系統治理表 JPA Repository
	 */
	private final MailClientConfigRepository repository;

	/**
	 * Redis 字串操作模板
	 */
	private final StringRedisTemplate stringRedisTemplate;

	/**
	 * JSON 序列化 / 反序列化工具（用於快取 {@link MailClientAuthPolicy}）
	 */
	private final ObjectMapper objectMapper;

	/**
	 * 上游系統治理策略設定屬性（嚴格模式開關與快取 TTL）
	 */
	private final MailClientPolicyProperties properties;

	/**
	 * 依 {@code appId} 透過 Redis Cache-Aside 解析上游系統治理策略。
	 *
	 * @param appId 上游系統唯一識別碼（對應 HTTP Header {@code X-App-Id}）
	 * @return 對應之治理策略；若查無紀錄或 {@code appId} 為空則回傳 {@link Optional#empty()}
	 */
	@Override
	public Optional<MailClientAuthPolicy> resolvePolicy(String appId) {
		if (appId == null || appId.isBlank()) {
			return Optional.empty();
		}

		String cacheKey = MailClientManagerAdapter.POLICY_CACHE_KEY_PREFIX + appId;

		// 1. 優先讀取 Redis 快取
		try {
			String cached = stringRedisTemplate.opsForValue().get(cacheKey);
			if (NOT_FOUND_SENTINEL.equals(cached)) {
				return Optional.empty();
			}
			if (cached != null && !cached.isBlank()) {
				return Optional.of(objectMapper.readValue(cached, MailClientAuthPolicy.class));
			}
		} catch (Exception ex) {
			log.warn("[ClientPolicy] 讀取 Redis 快取失敗，降級查詢資料庫。appId={}", appId, ex);
		}

		// 2. Cache Miss → 查詢資料庫
		Optional<MailClientAuthPolicy> policyOpt = repository.findById(appId).map(this::toAuthPolicy);

		// 3. 回填 Redis 快取（加上 0~5 秒隨機 Jitter 防止同時過期造成雪崩）
		try {
			if (policyOpt.isPresent()) {
				long ttl = properties.getCacheTtlSeconds() + ThreadLocalRandom.current().nextLong(6);
				stringRedisTemplate.opsForValue().set(
						cacheKey,
						objectMapper.writeValueAsString(policyOpt.get()),
						Duration.ofSeconds(ttl));
			} else {
				stringRedisTemplate.opsForValue().set(
						cacheKey,
						NOT_FOUND_SENTINEL,
						Duration.ofSeconds(properties.getNotFoundCacheTtlSeconds()));
			}
		} catch (Exception ex) {
			log.warn("[ClientPolicy] 回填 Redis 快取失敗（不影響本次查詢）。appId={}", appId, ex);
		}

		return policyOpt;
	}

	/**
	 * 判斷目前是否啟用嚴格模式（未註冊之 {@code appId} 一律拒絕存取）。
	 *
	 * @return {@code true} 表示嚴格模式；{@code false} 表示寬鬆模式
	 */
	@Override
	public boolean isStrictMode() {
		return properties.isStrictMode();
	}

	/**
	 * 將持久化實體轉換為執行期使用之 {@link MailClientAuthPolicy}。
	 *
	 * @param entity 上游系統治理表實體
	 * @return 執行期治理策略載體
	 */
	private MailClientAuthPolicy toAuthPolicy(MailClientConfigEntity entity) {
		return new MailClientAuthPolicy(
				entity.getAppId(),
				entity.getMaxPriority(),
				entity.getRateLimitMaxRequests(),
				entity.getRateLimitWindowSeconds(),
				entity.isEnabled(),
				entity.getApiKeyHash()
		);
	}
}
