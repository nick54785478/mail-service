package com.example.demo.application.port;

import java.util.Optional;

import com.example.demo.application.shared.dto.MailClientAuthPolicy;

/**
 * 上游系統治理策略解析介面（Mail Client Policy Resolver Port）。
 *
 * <p>
 * 供高併發寄信主流程快速取得指定 {@code appId} 的治理規則（最高優先級、專屬限流配額、Kill Switch 與直連金鑰雜湊），
 * 底層實作透過 Redis Cache-Aside 保護 MySQL 不受高頻查詢衝擊。
 * </p>
 */
public interface MailClientPolicyResolverPort {

	/**
	 * 依 {@code appId} 解析上游系統治理策略。
	 *
	 * @param appId 上游系統識別碼（對應 {@code X-App-Id}）
	 * @return 對應治理策略；若系統尚未登記則回傳 {@link Optional#empty()}
	 */
	Optional<MailClientAuthPolicy> resolvePolicy(String appId);

	/**
	 * 是否啟用嚴格模式（未登記的 {@code appId} 一律拒絕存取）。
	 *
	 * @return {@code true} 表示嚴格模式；{@code false} 表示寬鬆模式（套用預設策略）
	 */
	boolean isStrictMode();
}
