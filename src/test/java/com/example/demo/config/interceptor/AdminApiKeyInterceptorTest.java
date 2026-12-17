package com.example.demo.config.interceptor;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.example.demo.application.port.SecretEncoderPort;
import com.example.demo.application.shared.exception.MailClientUnauthorizedException;
import com.example.demo.config.properties.MailAdminProperties;

/**
 * {@link AdminApiKeyInterceptor} 單元測試。
 */
class AdminApiKeyInterceptorTest {

	private MailAdminProperties properties;
	private SecretEncoderPort secretEncoderPort;
	private AdminApiKeyInterceptor interceptor;

	@BeforeEach
	void setUp() {
		properties = new MailAdminProperties();
		properties.setEnabled(true);
		properties.setApiKey("mail-admin-dev-key");

		secretEncoderPort = mock(SecretEncoderPort.class);
		when(secretEncoderPort.encode("mail-admin-dev-key")).thenReturn("encoded-dev-key");
		when(secretEncoderPort.matches("mail-admin-dev-key", "encoded-dev-key")).thenReturn(true);
		when(secretEncoderPort.matches("wrong-key", "encoded-dev-key")).thenReturn(false);

		interceptor = new AdminApiKeyInterceptor(properties, secretEncoderPort);
	}

	/**
	 * Feature: 管理端 API 之 X-Admin-Key 驗證
	 * Scenario: 攜帶正確的 X-Admin-Key 放行請求
	 *   Given 管理員驗證已啟用且設定金鑰為 "mail-admin-dev-key"
	 *   When 請求 Header 帶入正確的 X-Admin-Key
	 *   Then preHandle 應回傳 true 放行
	 */
	@Test
	void shouldAllowWhenValidAdminKeyProvided() {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/mail-clients");
		request.addHeader(AdminApiKeyInterceptor.ADMIN_KEY_HEADER, "mail-admin-dev-key");

		assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
	}

	/**
	 * Feature: 管理端 API 之 X-Admin-Key 驗證
	 * Scenario: 支援設定檔直接存放 sha256: 加密密文
	 *   Given mail.admin.api-key 設定為 "sha256:abc123hash"
	 *   When 請求 Header 帶入對應明文且 SecretEncoderPort.matches 回傳 true
	 *   Then preHandle 應回傳 true 放行
	 */
	@Test
	void shouldSupportPreHashedAdminKeyInProperties() {
		properties.setApiKey("sha256:abc123hash");
		when(secretEncoderPort.matches("prod-admin-secret", "sha256:abc123hash")).thenReturn(true);

		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/mail-clients");
		request.addHeader(AdminApiKeyInterceptor.ADMIN_KEY_HEADER, "prod-admin-secret");

		assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
	}

	/**
	 * Feature: 管理端 API 之 X-Admin-Key 驗證
	 * Scenario: 缺少或提供錯誤的 X-Admin-Key 時拒絕存取
	 *   Given 管理員驗證已啟用
	 *   When 請求未帶 X-Admin-Key 或帶入錯誤金鑰
	 *   Then preHandle 應拋出 MailClientUnauthorizedException
	 */
	@Test
	void shouldRejectWhenAdminKeyMissingOrWrong() {
		MockHttpServletRequest missingReq = new MockHttpServletRequest("POST", "/api/v1/mail-clients");
		assertThrows(MailClientUnauthorizedException.class,
				() -> interceptor.preHandle(missingReq, new MockHttpServletResponse(), new Object()));

		MockHttpServletRequest wrongReq = new MockHttpServletRequest("POST", "/api/v1/mail-clients");
		wrongReq.addHeader(AdminApiKeyInterceptor.ADMIN_KEY_HEADER, "wrong-key");
		assertThrows(MailClientUnauthorizedException.class,
				() -> interceptor.preHandle(wrongReq, new MockHttpServletResponse(), new Object()));
	}

	/**
	 * Feature: 管理端 API 之 X-Admin-Key 驗證
	 * Scenario: 停用驗證開關時直接放行
	 *   Given mail.admin.enabled 設為 false
	 *   When 請求未帶任何 Header
	 *   Then preHandle 應直接回傳 true
	 */
	@Test
	void shouldAllowWhenDisabled() {
		properties.setEnabled(false);
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/mail-clients");

		assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
	}
}
