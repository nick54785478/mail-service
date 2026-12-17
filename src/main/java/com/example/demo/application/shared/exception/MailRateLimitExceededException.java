package com.example.demo.application.shared.exception;

/**
 * 應用層自定義例外：當寄信請求超過限流配額時拋出。
 */
public class MailRateLimitExceededException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final long retryAfterSeconds;

	public MailRateLimitExceededException(String message, long retryAfterSeconds) {
		super(message);
		this.retryAfterSeconds = retryAfterSeconds;
	}

	/**
	 * 建議呼叫端等待重試的秒數（對應 HTTP {@code Retry-After} Header）。
	 *
	 * @return 剩餘冷卻秒數
	 */
	public long getRetryAfterSeconds() {
		return retryAfterSeconds;
	}
}
