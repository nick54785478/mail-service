package com.example.demo.iface.resource.out;

import java.time.LocalDateTime;

import com.example.demo.application.shared.vo.MailPriority;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 上游系統治理設定之回應載體（Pure Data Carrier，轉換邏輯由 {@code MailClientResourceAssembler} 負責）。
 */
@Schema(description = "上游系統治理設定回應 (Resource)")
public record MailClientRetrievedResource(
		@Schema(description = "上游系統唯一識別碼", example = "auth-service")
		String appId,

		@Schema(description = "系統顯示名稱", example = "會員認證中心")
		String appName,

		@Schema(description = "負責團隊聯絡信箱", example = "auth-team@your-company.com")
		String ownerEmail,

		@Schema(description = "核准最高優先級", example = "HIGH")
		MailPriority maxPriority,

		@Schema(description = "專屬限流最大請求數（null 表示使用全域預設）", example = "200")
		Integer rateLimitMaxRequests,

		@Schema(description = "專屬限流時間視窗秒數（null 表示使用全域預設）", example = "60")
		Long rateLimitWindowSeconds,

		@Schema(description = "是否啟用", example = "true")
		boolean enabled,

		@Schema(description = "是否已設定直連 API Key", example = "false")
		boolean hasApiKey,

		@Schema(description = "建立時間")
		LocalDateTime createdAt,

		@Schema(description = "最後異動時間")
		LocalDateTime updatedAt
) {}
