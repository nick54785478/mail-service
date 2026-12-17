package com.example.demo.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * 上游系統治理管理端設定屬性（對應 {@code mail.admin.*}）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "mail.admin")
public class MailAdminProperties {

	/**
	 * 是否啟用管理 API（{@code /api/v1/mail-clients/**}）之 {@code X-Admin-Key} 驗證
	 */
	private boolean enabled = true;

	/**
	 * 管理員密鑰（正式環境請透過環境變數 {@code MAIL_ADMIN_API_KEY} 覆寫）
	 */
	private String apiKey = "mail-admin-dev-key";

	/**
	 * 啟動時是否自動初始化預設上游系統資料（正式環境建議設為 {@code false}）
	 */
	private boolean initSampleClients = true;
}
