package com.example.demo.application.port;

/**
 * 密鑰加密與驗證介面（Secret Encoder Port，遵循 {@code N + Ver + Port} 規範）。
 *
 * <p>
 * 負責隔離隨機金鑰產生、雜湊加密（如 SHA-256 / HMAC / BCrypt）與常數時間比對細節，
 * 讓 Application Layer 與 Config Layer 不直接依賴底層加密演算法實作。
 * </p>
 */
public interface SecretEncoderPort {

	/**
	 * 產生高強度隨機明文密鑰。
	 *
	 * @param prefix 密鑰前綴（例如 {@code "mk_"}，可為 {@code null} 或空字串）
	 * @return 新生成的隨機明文密鑰
	 */
	String generateRawSecret(String prefix);

	/**
	 * 將明文密鑰單向雜湊 / 加密為可持久化儲存之字串。
	 *
	 * @param rawSecret 明文密鑰
	 * @return 加密 / 雜湊後之字串（絕不包含明文）
	 */
	String encode(String rawSecret);

	/**
	 * 以常數時間比對驗證明文密鑰是否與已加密 / 雜湊值相符（防止時序攻擊）。
	 *
	 * @param rawSecret     呼叫端傳入之明文密鑰
	 * @param encodedSecret 系統儲存之雜湊值（或受支援之加密格式）
	 * @return {@code true} 表示驗證通過；{@code false} 表示不符
	 */
	boolean matches(String rawSecret, String encodedSecret);
}
