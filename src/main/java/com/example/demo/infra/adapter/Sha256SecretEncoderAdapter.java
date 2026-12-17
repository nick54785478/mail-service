package com.example.demo.infra.adapter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

import org.springframework.stereotype.Component;

import com.example.demo.application.port.SecretEncoderPort;

/**
 * {@link SecretEncoderPort} 的 SHA-256 + {@link SecureRandom} 基礎設施適配器實作。
 *
 * <p>
 * 提供：
 * <ul>
 * <li>256-bit 加密安全隨機密鑰生成（Base64URL 無填充編碼）。</li>
 * <li>SHA-256 單向雜湊（輸出 64 碼小寫十六進位字串）。</li>
 * <li>{@link MessageDigest#isEqual(byte[], byte[])} 常數時間比對，防範時序攻擊（Timing Attack）。</li>
 * </ul>
 * </p>
 */
@Component
class Sha256SecretEncoderAdapter implements SecretEncoderPort {

	/**
	 * 加密安全隨機數產生器
	 */
	private static final SecureRandom SECURE_RANDOM = new SecureRandom();

	/**
	 * 隨機密鑰位元組長度（32 bytes = 256 bits）
	 */
	private static final int SECRET_BYTE_LENGTH = 32;

	/**
	 * 雜湊密文前綴標記（用於設定檔中區分已預先雜湊之密鑰，如 {@code sha256:<64碼Hex>}）
	 */
	public static final String SHA256_PREFIX = "sha256:";

	/**
	 * 產生 256-bit 隨機明文密鑰。
	 *
	 * @param prefix 密鑰前綴（例如 {@code "mk_"}）
	 * @return 含前綴之隨機明文密鑰
	 */
	@Override
	public String generateRawSecret(String prefix) {
		byte[] bytes = new byte[SECRET_BYTE_LENGTH];
		SECURE_RANDOM.nextBytes(bytes);
		String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
		return (prefix != null ? prefix : "") + token;
	}

	/**
	 * 計算明文密鑰的 64 碼小寫 SHA-256 Hex 雜湊值。
	 *
	 * @param rawSecret 明文密鑰
	 * @return 64 碼小寫 SHA-256 Hex 字串
	 */
	@Override
	public String encode(String rawSecret) {
		if (rawSecret == null) {
			throw new IllegalArgumentException("rawSecret 不可為 null");
		}
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest(rawSecret.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(hash);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 algorithm not available", e);
		}
	}

	/**
	 * 以常數時間比對驗證明文與雜湊值是否一致。
	 *
	 * <p>
	 * 若 {@code encodedSecret} 帶有 {@code sha256:} 前綴會自動剝離後比對，方便設定檔直接存放預先加密的雜湊值。
	 * </p>
	 *
	 * @param rawSecret     待驗證之明文密鑰
	 * @param encodedSecret 預期的 SHA-256 Hex 雜湊值（可選帶 {@code sha256:} 前綴）
	 * @return {@code true} 表示一致；{@code false} 表示不一致
	 */
	@Override
	public boolean matches(String rawSecret, String encodedSecret) {
		if (rawSecret == null || rawSecret.isBlank() || encodedSecret == null || encodedSecret.isBlank()) {
			return false;
		}
		String expectedHash = encodedSecret.startsWith(SHA256_PREFIX)
				? encodedSecret.substring(SHA256_PREFIX.length())
				: encodedSecret;
		String actualHash = encode(rawSecret.trim());
		return MessageDigest.isEqual(
				actualHash.getBytes(StandardCharsets.UTF_8),
				expectedHash.trim().getBytes(StandardCharsets.UTF_8));
	}
}
