package com.example.demo.config.init;

import java.util.List;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.MailClientManagerPort;
import com.example.demo.application.service.MailClientConfigApplicationService;
import com.example.demo.application.shared.command.CreateMailClientCommand;
import com.example.demo.application.shared.dto.MailClientCreatedResult;
import com.example.demo.application.shared.vo.MailPriority;
import com.example.demo.config.properties.MailAdminProperties;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 系統啟動資料初始化器（{@code config.init}）。
 *
 * <p>
 * 於 Spring Boot 啟動完成後，依 {@code mail.admin.init-sample-clients} 開關決定是否冪等初始化預設上游系統治理資料
 * （包含 {@code auth-service}、{@code order-service}、{@code marketing-service}）。
 * 若資料已存在於 {@code MAIL_CLIENT_CONFIG} 則自動略過，確保多次重啟安全冪等。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MailClientDataInitializer implements ApplicationRunner {

	private final MailAdminProperties adminProperties;
	private final MailClientManagerPort mailClientManagerPort;
	private final MailClientConfigApplicationService clientConfigService;

	/**
	 * 啟動完成後執行預設上游系統資料初始化。
	 *
	 * @param args Spring Boot 啟動參數
	 */
	@Override
	public void run(ApplicationArguments args) {
		if (!adminProperties.isInitSampleClients()) {
			log.debug("[MailClientDataInitializer] init-sample-clients=false，略過預設上游系統初始化");
			return;
		}

		List<CreateMailClientCommand> defaultClients = List.of(
				new CreateMailClientCommand(
						"auth-service", "會員認證中心", "auth-team@your-company.com",
						MailPriority.HIGH, 300, 60L, true),
				new CreateMailClientCommand(
						"order-service", "訂單交易中心", "order-team@your-company.com",
						MailPriority.NORMAL, 150, 60L, true),
				new CreateMailClientCommand(
						"marketing-service", "行銷推播中心", "marketing-team@your-company.com",
						MailPriority.BULK, 50, 60L, true)
		);

		int createdCount = 0;
		for (CreateMailClientCommand command : defaultClients) {
			if (mailClientManagerPort.existsByAppId(command.appId())) {
				continue;
			}
			MailClientCreatedResult result = clientConfigService.createClient(command);
			createdCount++;
			if (result.rawApiKey() != null) {
				log.info("[MailClientDataInitializer] 初始化直連上游系統 appId={}, 一次性開發用 X-Api-Key={}",
						command.appId(), result.rawApiKey());
			}
		}

		if (createdCount > 0) {
			log.info("[MailClientDataInitializer] 預設上游系統初始化完成，本次新增 {} 筆", createdCount);
		}
	}
}
