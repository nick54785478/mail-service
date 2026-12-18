package com.example.demo.iface.assembler;

import java.util.List;

import org.springframework.stereotype.Component;

import com.example.demo.application.shared.command.PublishAndSendMailCommand;
import com.example.demo.application.shared.command.PublishBatchMailCommand;
import com.example.demo.application.shared.dto.MailBatchAcceptedResult;
import com.example.demo.iface.resource.in.PublishAndSendMailResource;
import com.example.demo.iface.resource.in.PublishBatchMailResource;
import com.example.demo.iface.resource.out.MailBatchAcceptedResource;

/**
 * 郵件寄送介面層轉換器（Anti-Corruption Layer Assembler）。
 *
 * <p>
 * 負責表現層 Resource 與應用層 Command / Result 之間的轉換，維持 Resource 純資料載體職責。
 * </p>
 */
@Component
public class MailResourceAssembler {

	/**
	 * 將單筆發信請求 Resource 與呼叫端識別 Header 轉換為應用層命令物件。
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

	/**
	 * 將批次發信請求 Resource 轉換為應用層 {@link PublishBatchMailCommand}。
	 *
	 * @param resource 批次發信請求載體
	 * @param appId    來源系統識別碼
	 * @param apiKey   直連模式 API Key
	 * @return 應用層 {@link PublishBatchMailCommand}
	 */
	public PublishBatchMailCommand toBatchCommand(PublishBatchMailResource resource, String appId, String apiKey) {
		List<PublishBatchMailCommand.BatchMailItem> items = resource.items().stream()
				.map(item -> new PublishBatchMailCommand.BatchMailItem(
						item.getEmail(),
						item.getSubject(),
						item.getContent(),
						item.getTargetId(),
						item.getPriority()))
				.toList();
		return new PublishBatchMailCommand(appId, apiKey, items);
	}

	/**
	 * 將批次寄信結果轉換為對外回應 {@link MailBatchAcceptedResource}。
	 *
	 * @param result 應用層批次收受結果
	 * @return 對外回應 Resource
	 */
	public MailBatchAcceptedResource toBatchAcceptedResource(MailBatchAcceptedResult result) {
		return new MailBatchAcceptedResource(
				"200",
				"批次寄信請求已收受",
				result.acceptedCount(),
				result.effectivePriority()
		);
	}
}
