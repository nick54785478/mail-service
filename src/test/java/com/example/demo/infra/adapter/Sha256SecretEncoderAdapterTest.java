package com.example.demo.infra.adapter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * {@link Sha256SecretEncoderAdapter} 單元測試。
 */
class Sha256SecretEncoderAdapterTest {

	private final Sha256SecretEncoderAdapter encoder = new Sha256SecretEncoderAdapter();

	/**
	 * Feature: 密鑰產生與 SHA-256 加密驗證
	 * Scenario: 產生隨機明文金鑰、進行單向雜湊並以常數時間比對驗證
	 *   Given 透過 generateRawSecret("mk_") 產生隨機明文密鑰
	 *   When 呼叫 encode 計算雜湊並以 matches 驗證（含純 Hex 與 sha256: 前綴）
	 *   Then 應產出 64 碼 SHA-256 雜湊，正確明文應比對通過，錯誤明文應回傳 false
	 */
	@Test
	void shouldGenerateEncodeAndMatchSecrets() {
		String raw1 = encoder.generateRawSecret("mk_");
		String raw2 = encoder.generateRawSecret("mk_");

		assertTrue(raw1.startsWith("mk_"));
		assertNotEquals(raw1, raw2);

		String hash = encoder.encode(raw1);
		assertEquals(64, hash.length());
		assertTrue(encoder.matches(raw1, hash));
		assertTrue(encoder.matches(raw1, Sha256SecretEncoderAdapter.SHA256_PREFIX + hash));
		assertFalse(encoder.matches("mk_wrong_secret", hash));
		assertFalse(encoder.matches(null, hash));
	}
}
