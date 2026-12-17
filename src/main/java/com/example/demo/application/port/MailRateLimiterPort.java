package com.example.demo.application.port;

import com.example.demo.application.shared.exception.MailRateLimitExceededException;

/**
 * 郵件發送限流介面（Mail Rate Limiter Port）。
 *
 * <p>
 * 負責在寄信請求進入 Outbox 前進行多維度頻率檢核（來源系統配額與同收件人防刷），
 * 支援由上游系統治理表（{@code MAIL_CLIENT_CONFIG}）動態覆寫單一系統的專屬限流配額。
 * </p>
 */
public interface MailRateLimiterPort {

	/**
	 * 使用全域預設配額檢查並消耗一次發信配額。
	 *
	 * @param clientId       來源系統識別（對應 {@code X-App-Id}）
	 * @param recipientEmail 收件人 Email 地址
	 * @throws MailRateLimitExceededException 當頻率超過配額時拋出
	 */
	default void checkAndAcquire(String clientId, String recipientEmail) {
		checkAndAcquire(clientId, recipientEmail, null, null);
	}

	/**
	 * 檢查並消耗一次發信配額，並允許覆寫該來源系統的專屬限流配額。
	 *
	 * @param clientId                  來源系統識別（對應 {@code X-App-Id}）
	 * @param recipientEmail            收件人 Email 地址
	 * @param customClientMaxRequests   該系統專屬最大請求數（{@code null} 則套用全域預設）
	 * @param customClientWindowSeconds 該系統專屬視窗秒數（{@code null} 則套用全域預設）
	 * @throws MailRateLimitExceededException 當來源系統或收件人發信頻率超過配額時拋出
	 */
	void checkAndAcquire(String clientId, String recipientEmail,
			Integer customClientMaxRequests, Long customClientWindowSeconds);
}
