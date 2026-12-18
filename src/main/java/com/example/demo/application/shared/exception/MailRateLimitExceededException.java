package com.example.demo.application.shared.exception;

import com.example.demo.application.shared.vo.RateLimitDimension;

/**
 * 應用層自定義例外：當寄信請求超過限流配額時拋出。
 *
 * <p>
 * 攜帶限流維度（{@link RateLimitDimension}）、配額上限、剩餘額度與剩餘冷卻秒數，
 * 供介面層回傳語意化子錯誤碼與標準 {@code Retry-After} / {@code X-RateLimit-*} Header。
 * </p>
 */
public class MailRateLimitExceededException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final RateLimitDimension dimension;
	private final int limit;
	private final long remaining;
	private final long retryAfterSeconds;

	public MailRateLimitExceededException(
			RateLimitDimension dimension,
			String message,
			int limit,
			long remaining,
			long retryAfterSeconds) {
		super(message);
		this.dimension = dimension != null ? dimension : RateLimitDimension.CLIENT_QUOTA;
		this.limit = limit;
		this.remaining = Math.max(remaining, 0L);
		this.retryAfterSeconds = Math.max(retryAfterSeconds, 1L);
	}

	public RateLimitDimension getDimension() {
		return dimension;
	}

	/**
	 * 取得語意化錯誤碼（例如 {@code 429-CLIENT-QUOTA} 或 {@code 429-RECIPIENT-FLOOD}）。
	 */
	public String getErrorCode() {
		return dimension.getErrorCode();
	}

	/**
	 * 時間視窗內允許的最大配額（對應 {@code X-RateLimit-Limit} Header）。
	 */
	public int getLimit() {
		return limit;
	}

	/**
	 * 當前視窗剩餘可用配額（對應 {@code X-RateLimit-Remaining} Header）。
	 */
	public long getRemaining() {
		return remaining;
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
