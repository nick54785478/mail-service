package com.example.demo.application.shared.vo;

/**
 * 限流觸發維度列舉（對應 {@code HTTP 429} 細分錯誤碼，協助非同步呼叫端判斷是否重試）。
 */
public enum RateLimitDimension {

	/**
	 * 來源系統配額超限（可重試：建議呼叫端依 {@code Retry-After + Random Jitter} 延遲重送）
	 */
	CLIENT_QUOTA("429-CLIENT-QUOTA"),

	/**
	 * 單一收件人防刷超限（不建議盲目重試：應記錄告警或轉入上游 DLT 排查是否重複觸發）
	 */
	RECIPIENT_FLOOD("429-RECIPIENT-FLOOD"),

	/**
	 * Fail-Close 模式下 Redis 限流服務暫時不可用（可重試：建議指數退避重送）
	 */
	SERVICE_UNAVAILABLE("429-RATE-LIMITER-UNAVAILABLE");

	private final String errorCode;

	RateLimitDimension(String errorCode) {
		this.errorCode = errorCode;
	}

	/**
	 * 取得對外回應之語意化錯誤碼。
	 *
	 * @return 細分錯誤碼字串（例如 {@code "429-CLIENT-QUOTA"}）
	 */
	public String getErrorCode() {
		return errorCode;
	}
}
