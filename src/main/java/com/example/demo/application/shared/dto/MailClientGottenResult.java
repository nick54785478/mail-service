package com.example.demo.application.shared.dto;

import java.time.LocalDateTime;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 上游系統治理設定查詢結果載體（Pure Data Carrier，不含敏感之 API Key 雜湊值）。
 *
 * @param appId                  上游系統唯一識別碼
 * @param appName                系統顯示名稱
 * @param ownerEmail             負責團隊聯絡信箱
 * @param maxPriority            核准最高優先級
 * @param rateLimitMaxRequests   專屬限流最大請求數（{@code null} 表示採用全域預設）
 * @param rateLimitWindowSeconds 專屬限流視窗秒數（{@code null} 表示採用全域預設）
 * @param enabled                是否啟用（Kill Switch）
 * @param hasApiKey              是否已設定直連 API Key
 * @param createdAt              建立時間
 * @param updatedAt              最後異動時間
 */
public record MailClientGottenResult(
		String appId,
		String appName,
		String ownerEmail,
		MailPriority maxPriority,
		Integer rateLimitMaxRequests,
		Long rateLimitWindowSeconds,
		boolean enabled,
		boolean hasApiKey,
		LocalDateTime createdAt,
		LocalDateTime updatedAt
) {}
