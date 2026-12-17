package com.example.demo.iface.resource.in;

import com.example.demo.application.shared.vo.MailPriority;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 註冊上游系統治理設定之請求載體（Pure Data Carrier）。
 */
@Schema(description = "註冊上游系統治理設定請求 (Resource)")
public record CreateMailClientResource(

		@NotBlank(message = "APP_ID 不可為空")
		@Size(max = 64, message = "APP_ID 長度不可超過 64")
		@Pattern(regexp = "^[a-zA-Z0-9._-]+$", message = "APP_ID 僅允許英數字、點、底線與連字號")
		@Schema(description = "上游系統唯一識別碼（對應 X-App-Id Header）", example = "auth-service", requiredMode = Schema.RequiredMode.REQUIRED)
		String appId,

		@NotBlank(message = "系統名稱不可為空")
		@Size(max = 100, message = "系統名稱長度不可超過 100")
		@Schema(description = "系統顯示名稱", example = "會員認證中心", requiredMode = Schema.RequiredMode.REQUIRED)
		String appName,

		@NotBlank(message = "負責團隊信箱不可為空")
		@Email(message = "負責團隊信箱格式不正確")
		@Size(max = 150, message = "負責團隊信箱長度不可超過 150")
		@Schema(description = "負責團隊聯絡信箱", example = "auth-team@your-company.com", requiredMode = Schema.RequiredMode.REQUIRED)
		String ownerEmail,

		@Schema(description = "核准的最高優先級（預設 NORMAL）", example = "HIGH", defaultValue = "NORMAL")
		MailPriority maxPriority,

		@Min(value = 1, message = "限流配額至少須為 1")
		@Schema(description = "專屬限流最大請求數（可選，未填則套用全域預設）", example = "200")
		Integer rateLimitMaxRequests,

		@Min(value = 1, message = "限流視窗秒數至少須為 1")
		@Schema(description = "專屬限流時間視窗秒數（可選，未填則套用全域預設）", example = "60")
		Long rateLimitWindowSeconds,

		@Schema(description = "（保留相容欄位）因強制直連驗證政策，系統建立時一律自動配發一次性明文 API Key", example = "true", defaultValue = "true")
		Boolean generateApiKey
) {}
