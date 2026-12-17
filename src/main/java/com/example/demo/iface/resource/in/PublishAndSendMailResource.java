package com.example.demo.iface.resource.in;

import com.example.demo.application.shared.vo.MailPriority;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * 發送非同步郵件之請求載體（Pure Data Carrier）。
 */
@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "發送郵件請求資料模型 (Resource)")
public class PublishAndSendMailResource {

	@NotBlank(message = "收件人 Email 不可為空")
	@Email(message = "收件人 Email 格式不正確")
	@Schema(description = "收件人的 Email 地址", example = "user@example.com", requiredMode = Schema.RequiredMode.REQUIRED)
	private String email;

	@NotBlank(message = "信件主旨不可為空")
	@Schema(description = "信件主旨標題", example = "這是一封系統通知信", requiredMode = Schema.RequiredMode.REQUIRED)
	private String subject;

	@NotBlank(message = "信件內容不可為空")
	@Schema(description = "信件內容 (支援 HTML 格式)", example = "<p>您好，感謝您的註冊。</p>", requiredMode = Schema.RequiredMode.REQUIRED)
	private String content;

	@Schema(description = "外部業務關聯代碼 (可選)", example = "ORDER-20261201-001")
	private String targetId;

	@Schema(description = "期望寄信優先級（可選，預設 NORMAL；最終受該系統核准最高優先級限制）", example = "NORMAL", defaultValue = "NORMAL")
	private MailPriority priority;

}
