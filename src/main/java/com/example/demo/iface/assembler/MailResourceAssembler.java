package com.example.demo.iface.assembler;

import org.springframework.stereotype.Component;

import com.example.demo.application.shared.command.PublishAndSendMailCommand;
import com.example.demo.iface.resource.in.PublishAndSendMailResource;

/**
 * 郵件寄送介面層轉換器（Anti-Corruption Layer Assembler）。
 *
 * <p>
 * 負責將表現層的 {@link PublishAndSendMailResource} 轉換為應用層的 {@link PublishAndSendMailCommand}。
 * </p>
 */
@Component
public class MailResourceAssembler {

	/**
	 * 將發信請求 Resource 與呼叫端識別 Header 轉換為應用層命令物件。
	 *
	 * @param resource 發信請求載體
	 * @param appId    來源系統識別碼（對應 HTTP Header {@code X-App-Id}）
	 * @param apiKey   直連模式 API Key（對應 HTTP Header {@code X-Api-Key}，可選）
	 * @return 應用層 {@link PublishAndSendMailCommand}
	 */
	public PublishAndSendMailCommand toCommand(PublishAndSendMailResource resource, String appId, String apiKey) {
		return new PublishAndSendMailCommand(
				resource.getEmail(),
				resource.getSubject(),
				resource.getContent(),
				resource.getTargetId(),
				appId,
				apiKey,
				resource.getPriority()
		);
	}
}
