package com.example.demo.application.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.example.demo.application.port.MailClientManagerPort;
import com.example.demo.application.port.SecretEncoderPort;
import com.example.demo.application.shared.command.CreateMailClientCommand;
import com.example.demo.application.shared.command.UpdateMailClientCommand;
import com.example.demo.application.shared.dto.MailClientCreatedResult;
import com.example.demo.application.shared.dto.MailClientGottenResult;
import com.example.demo.application.shared.exception.MailClientAlreadyExistsException;
import com.example.demo.application.shared.exception.MailClientNotFoundException;
import com.example.demo.application.shared.vo.MailPriority;

/**
 * {@link MailClientConfigApplicationService} 單元測試。
 */
class MailClientConfigApplicationServiceTest {

	private MailClientManagerPort port;
	private SecretEncoderPort secretEncoderPort;
	private MailClientConfigApplicationService service;

	@BeforeEach
	void setUp() {
		port = mock(MailClientManagerPort.class);
		secretEncoderPort = mock(SecretEncoderPort.class);
		when(secretEncoderPort.generateRawSecret("mk_")).thenReturn("mk_generated_token_12345");
		when(secretEncoderPort.encode("mk_generated_token_12345"))
				.thenReturn("a".repeat(64));
		service = new MailClientConfigApplicationService(port, secretEncoderPort);
	}

	/**
	 * Feature: 上游系統治理設定開通
	 * Scenario: 即使 generateApiKey 傳入 false 仍強制配發一次性 API Key（ADR-003）
	 *   Given 系統中尚未存在 appId 為 "order-service" 的紀錄
	 *   When 呼叫 createClient 且 generateApiKey 為 false
	 *   Then 仍應強制配發 "mk_" 開頭的一次性明文 API Key 並寫入 64 碼 SHA-256 雜湊
	 */
	@Test
	void shouldAlwaysGenerateApiKeyEvenWhenFlagIsFalse() {
		CreateMailClientCommand cmd = new CreateMailClientCommand(
				"order-service", "訂單中心", "order@company.com", MailPriority.NORMAL, 100, 60L, false);
		MailClientGottenResult saved = sampleResult("order-service", MailPriority.NORMAL, true, true);
		when(port.existsByAppId("order-service")).thenReturn(false);
		when(port.create(eq(cmd), eq("a".repeat(64)))).thenReturn(saved);

		MailClientCreatedResult result = service.createClient(cmd);

		assertEquals("order-service", result.client().appId());
		assertNotNull(result.rawApiKey());
		assertTrue(result.rawApiKey().startsWith("mk_"));
		verify(port).create(eq(cmd), eq("a".repeat(64)));
	}

	/**
	 * Feature: 上游系統治理設定開通
	 * Scenario: 採用直連模式註冊上游系統並配發一次性 API Key
	 *   Given 系統中尚未存在 appId 為 "auth-service" 的紀錄
	 *   When 呼叫 createClient 且 generateApiKey 為 true
	 *   Then 應回傳 "mk_" 開頭的一次性明文 API Key，並將 64 碼 SHA-256 Hex 雜湊寫入持久化層
	 */
	@Test
	void shouldCreateClientWithGeneratedApiKeyAndSha256Hash() {
		CreateMailClientCommand cmd = new CreateMailClientCommand(
				"auth-service", "認證中心", "auth@company.com", MailPriority.HIGH, 300, 60L, true);
		MailClientGottenResult saved = sampleResult("auth-service", MailPriority.HIGH, true, true);
		when(port.existsByAppId("auth-service")).thenReturn(false);
		when(port.create(eq(cmd), any())).thenReturn(saved);

		MailClientCreatedResult result = service.createClient(cmd);

		assertNotNull(result.rawApiKey());
		assertTrue(result.rawApiKey().startsWith("mk_"));

		ArgumentCaptor<String> hashCaptor = ArgumentCaptor.forClass(String.class);
		verify(port).create(eq(cmd), hashCaptor.capture());
		assertEquals(64, hashCaptor.getValue().length());
		assertEquals("a".repeat(64), hashCaptor.getValue());
	}

	/**
	 * Feature: 上游系統治理設定開通
	 * Scenario: 重複註冊已存在的 APP_ID
	 *   Given 系統中已存在 appId 為 "auth-service" 的紀錄
	 *   When 再次呼叫 createClient 建立相同 appId
	 *   Then 應拋出 MailClientAlreadyExistsException 且不應觸發持久化寫入
	 */
	@Test
	void shouldThrow409WhenAppIdAlreadyExists() {
		CreateMailClientCommand cmd = new CreateMailClientCommand(
				"auth-service", "認證中心", "auth@company.com", MailPriority.HIGH, 300, 60L, false);
		when(port.existsByAppId("auth-service")).thenReturn(true);

		assertThrows(MailClientAlreadyExistsException.class, () -> service.createClient(cmd));
		verify(port, never()).create(any(), any());
	}

	/**
	 * Feature: 上游系統治理設定查詢
	 * Scenario: 查詢不存在的 APP_ID
	 *   Given 持久化層查無 appId 為 "unknown" 的紀錄
	 *   When 呼叫 getClient("unknown")
	 *   Then 應拋出 MailClientNotFoundException
	 */
	@Test
	void shouldThrow404WhenClientNotFound() {
		when(port.findByAppId("unknown")).thenReturn(Optional.empty());

		assertThrows(MailClientNotFoundException.class, () -> service.getClient("unknown"));
	}

	/**
	 * Feature: 上游系統治理設定維護與金鑰輪換
	 * Scenario: 執行更新設定、Kill Switch 停權、輪換 API Key 與刪除完整生命週期
	 *   Given 系統中已存在 appId 為 "auth-service" 的紀錄
	 *   When 依序呼叫 updateClient、listClients、toggleClientStatus(false)、rotateApiKey 與 deleteClient
	 *   Then 各操作皆應成功回傳更新後狀態，輪換應產出新明文 Key，並最終完成刪除
	 */
	@Test
	void shouldUpdateAndToggleAndRotateAndDeleteClient() {
		when(port.existsByAppId("auth-service")).thenReturn(true);
		when(port.findAll()).thenReturn(List.of(sampleResult("auth-service", MailPriority.HIGH, true, true)));

		UpdateMailClientCommand updateCmd = new UpdateMailClientCommand(
				"認證中心 v2", "auth2@company.com", MailPriority.NORMAL, 150, 60L, true);
		when(port.update("auth-service", updateCmd))
				.thenReturn(sampleResult("auth-service", MailPriority.NORMAL, true, true));

		MailClientGottenResult updated = service.updateClient("auth-service", updateCmd);
		assertEquals(MailPriority.NORMAL, updated.maxPriority());
		assertEquals(1, service.listClients().size());

		when(port.updateEnabled("auth-service", false))
				.thenReturn(sampleResult("auth-service", MailPriority.NORMAL, false, true));
		MailClientGottenResult disabled = service.toggleClientStatus("auth-service", false);
		assertFalse(disabled.enabled());

		when(port.updateApiKeyHash(eq("auth-service"), any()))
				.thenReturn(sampleResult("auth-service", MailPriority.NORMAL, false, true));
		MailClientCreatedResult rotated = service.rotateApiKey("auth-service");
		assertNotNull(rotated.rawApiKey());
		assertTrue(rotated.rawApiKey().startsWith("mk_"));

		service.deleteClient("auth-service");
		verify(port).deleteByAppId("auth-service");
	}

	private static MailClientGottenResult sampleResult(String appId, MailPriority priority, boolean enabled, boolean hasApiKey) {
		return new MailClientGottenResult(
				appId, "Test App", "owner@company.com", priority, 100, 60L,
				enabled, hasApiKey, LocalDateTime.now(), LocalDateTime.now());
	}
}
