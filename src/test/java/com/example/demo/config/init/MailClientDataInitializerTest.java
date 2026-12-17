package com.example.demo.config.init;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

import com.example.demo.application.port.MailClientManagerPort;
import com.example.demo.application.service.MailClientConfigApplicationService;
import com.example.demo.application.shared.dto.MailClientCreatedResult;
import com.example.demo.application.shared.dto.MailClientGottenResult;
import com.example.demo.application.shared.vo.MailPriority;
import com.example.demo.config.properties.MailAdminProperties;

/**
 * {@link MailClientDataInitializer} 單元測試。
 */
class MailClientDataInitializerTest {

	private MailAdminProperties properties;
	private MailClientManagerPort managerPort;
	private MailClientConfigApplicationService clientConfigService;
	private MailClientDataInitializer initializer;

	@BeforeEach
	void setUp() {
		properties = new MailAdminProperties();
		properties.setInitSampleClients(true);
		managerPort = mock(MailClientManagerPort.class);
		clientConfigService = mock(MailClientConfigApplicationService.class);
		initializer = new MailClientDataInitializer(properties, managerPort, clientConfigService);
	}

	/**
	 * Feature: 啟動預設上游系統資料初始化
	 * Scenario: 首次啟動時建立三組預設上游系統，已存在者冪等略過
	 *   Given initSampleClients=true，且 auth-service 已存在、order-service 與 marketing-service 尚未存在
	 *   When 執行 MailClientDataInitializer.run
	 *   Then 應僅建立缺少的 2 筆資料，不重複建立 auth-service
	 */
	@Test
	void shouldIdempotentlyCreateMissingDefaultClients() {
		when(managerPort.existsByAppId("auth-service")).thenReturn(true);
		when(managerPort.existsByAppId("order-service")).thenReturn(false);
		when(managerPort.existsByAppId("marketing-service")).thenReturn(false);

		MailClientGottenResult dummy = new MailClientGottenResult(
				"dummy", "Dummy", "a@b.com", MailPriority.NORMAL, 100, 60L,
				true, false, LocalDateTime.now(), LocalDateTime.now());
		when(clientConfigService.createClient(any())).thenReturn(new MailClientCreatedResult(dummy, null));

		initializer.run(new DefaultApplicationArguments());

		verify(clientConfigService, times(2)).createClient(any());
	}

	/**
	 * Feature: 啟動預設上游系統資料初始化
	 * Scenario: 關閉初始化開關時略過執行
	 *   Given mail.admin.init-sample-clients 設為 false
	 *   When 執行 MailClientDataInitializer.run
	 *   Then 不應查詢或建立任何資料
	 */
	@Test
	void shouldSkipWhenInitSampleClientsDisabled() {
		properties.setInitSampleClients(false);

		initializer.run(new DefaultApplicationArguments());

		verify(managerPort, never()).existsByAppId(any());
		verify(clientConfigService, never()).createClient(any());
	}
}
