package com.example.demo.application.shared.dto;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 寄信執行期使用之上游系統治理策略載體（由快取解析器回傳，內部使用不對外暴露）。
 *
 * @param appId                  上游系統識別碼
 * @param maxPriority            核准的最高可用優先級
 * @param rateLimitMaxRequests   專屬限流最大請求數（{@code null} 表示採用全域預設）
 * @param rateLimitWindowSeconds 專屬限流視窗秒數（{@code null} 表示採用全域預設）
 * @param enabled                是否啟用（Kill Switch）
 * @param apiKeyHash             直連模式 API Key SHA-256 雜湊（{@code null} 表示免驗 Key / Gateway 模式）
 */
public record MailClientAuthPolicy(
		String appId,
		MailPriority maxPriority,
		Integer rateLimitMaxRequests,
		Long rateLimitWindowSeconds,
		boolean enabled,
		String apiKeyHash
) {}
