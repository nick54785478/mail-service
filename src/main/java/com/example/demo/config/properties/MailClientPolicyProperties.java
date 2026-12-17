package com.example.demo.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * 上游系統治理策略設定屬性（對應 {@code mail.client-policy.*}）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "mail.client-policy")
public class MailClientPolicyProperties {

	/**
	 * 是否啟用嚴格模式：true 表示未登記於 MAIL_CLIENT_CONFIG 的 X-App-Id 一律回傳 403；
	 * false（預設）表示寬鬆模式，未登記系統套用 NORMAL 上限與全域限流預設值。
	 */
	private boolean strictMode = false;

	/**
	 * Redis 治理策略快取 TTL（秒）
	 */
	private long cacheTtlSeconds = 60L;

	/**
	 * 查無 APP_ID 時寫入防穿透標記的短 TTL（秒）
	 */
	private long notFoundCacheTtlSeconds = 30L;
}
