package com.example.demo.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * 郵件發送限流設定屬性（對應 {@code mail.rate-limit.*}）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "mail.rate-limit")
public class MailRateLimitProperties {

	/**
	 * 是否啟用限流機制
	 */
	private boolean enabled = true;

	/**
	 * Redis 異常時是否採 Fail-Open（true：放行避免影響寄信；false：拒絕請求）
	 */
	private boolean failOpen = true;

	/**
	 * 來源系統（X-App-Id）限流設定
	 */
	private LimitRule client = new LimitRule(100, 60);

	/**
	 * 單一收件人（Email）防刷限流設定
	 */
	private LimitRule recipient = new LimitRule(5, 60);

	@Data
	public static class LimitRule {

		/**
		 * 時間視窗內允許的最大請求次數
		 */
		private int maxRequests;

		/**
		 * 時間視窗長度（秒）
		 */
		private long windowSeconds;

		public LimitRule() {
		}

		public LimitRule(int maxRequests, long windowSeconds) {
			this.maxRequests = maxRequests;
			this.windowSeconds = windowSeconds;
		}
	}
}
