package com.example.demo.iface.resource.in;

import com.example.demo.application.shared.vo.MailPriority;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 更新上游系統治理設定之請求載體（Pure Data Carrier）。
 */
@Schema(description = "更新上游系統治理設定請求 (Resource)")
public record UpdateMailClientResource(

		@NotBlank(message = "系統名稱不可為空")
		@Size(max = 100, message = "系統名稱長度不可超過 100")
		@Schema(description = "系統顯示名稱", example = "會員認證中心", requiredMode = Schema.RequiredMode.REQUIRED)
		String appName,

		@NotBlank(message = "負責團隊信箱不可為空")
		@Email(message = "負責團隊信箱格式不正確")
		@Size(max = 150, message = "負責團隊信箱長度不可超過 150")
		@Schema(description = "負責團隊聯絡信箱", example = "auth-team@your-company.com", requiredMode = Schema.RequiredMode.REQUIRED)
		String ownerEmail,

		@NotNull(message = "最高優先級不可為空")
		@Schema(description = "核准的最高優先級", example = "HIGH", requiredMode = Schema.RequiredMode.REQUIRED)
		MailPriority maxPriority,

		@Min(value = 1, message = "限流配額至少須為 1")
		@Schema(description = "專屬限流最大請求數（可選，填 null 則回退全域預設）", example = "200")
		Integer rateLimitMaxRequests,

		@Min(value = 1, message = "限流視窗秒數至少須為 1")
		@Schema(description = "專屬限流時間視窗秒數（可選，填 null 則回退全域預設）", example = "60")
		Long rateLimitWindowSeconds,

		@NotNull(message = "啟用狀態不可為空")
		@Schema(description = "是否啟用（false 表示停權）", example = "true", requiredMode = Schema.RequiredMode.REQUIRED)
		Boolean enabled
) {}
