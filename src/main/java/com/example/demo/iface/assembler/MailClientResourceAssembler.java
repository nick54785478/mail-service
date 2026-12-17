package com.example.demo.iface.assembler;

import java.util.List;

import org.springframework.stereotype.Component;

import com.example.demo.application.shared.command.CreateMailClientCommand;
import com.example.demo.application.shared.command.UpdateMailClientCommand;
import com.example.demo.application.shared.dto.MailClientCreatedResult;
import com.example.demo.application.shared.dto.MailClientGottenResult;
import com.example.demo.iface.resource.in.CreateMailClientResource;
import com.example.demo.iface.resource.in.UpdateMailClientResource;
import com.example.demo.iface.resource.out.MailClientCreatedResource;
import com.example.demo.iface.resource.out.MailClientRetrievedResource;

/**
 * 上游系統治理介面層轉換器（Anti-Corruption Layer Assembler）。
 *
 * <p>
 * 負責 Presentation Layer ({@code iface}) 與 Application Layer ({@code application}) 之間的
 * Resource、Command 與 Result 物件轉換，確保所有 Resource 維持純資料載體（Pure Data Carrier）職責。
 * </p>
 */
@Component
public class MailClientResourceAssembler {

	/**
	 * 將建立請求 Resource 轉換為應用層 {@link CreateMailClientCommand}。
	 *
	 * @param resource 建立請求載體
	 * @return 建立命令物件
	 */
	public CreateMailClientCommand toCreateCommand(CreateMailClientResource resource) {
		return new CreateMailClientCommand(
				resource.appId(),
				resource.appName(),
				resource.ownerEmail(),
				resource.maxPriority(),
				resource.rateLimitMaxRequests(),
				resource.rateLimitWindowSeconds(),
				Boolean.TRUE.equals(resource.generateApiKey())
		);
	}

	/**
	 * 將更新請求 Resource 轉換為應用層 {@link UpdateMailClientCommand}。
	 *
	 * @param resource 更新請求載體
	 * @return 更新命令物件
	 */
	public UpdateMailClientCommand toUpdateCommand(UpdateMailClientResource resource) {
		return new UpdateMailClientCommand(
				resource.appName(),
				resource.ownerEmail(),
				resource.maxPriority(),
				resource.rateLimitMaxRequests(),
				resource.rateLimitWindowSeconds(),
				Boolean.TRUE.equals(resource.enabled())
		);
	}

	/**
	 * 將應用層查詢結果轉換為對外回應 {@link MailClientRetrievedResource}。
	 *
	 * @param result 應用層查詢結果 DTO
	 * @return 對外回應 Resource
	 */
	public MailClientRetrievedResource toRetrievedResource(MailClientGottenResult result) {
		return new MailClientRetrievedResource(
				result.appId(),
				result.appName(),
				result.ownerEmail(),
				result.maxPriority(),
				result.rateLimitMaxRequests(),
				result.rateLimitWindowSeconds(),
				result.enabled(),
				result.hasApiKey(),
				result.createdAt(),
				result.updatedAt()
		);
	}

	/**
	 * 批次將應用層查詢結果列表轉換為對外回應列表。
	 *
	 * @param results 應用層查詢結果列表
	 * @return 對外回應 Resource 列表
	 */
	public List<MailClientRetrievedResource> toRetrievedResources(List<MailClientGottenResult> results) {
		return results.stream()
				.map(this::toRetrievedResource)
				.toList();
	}

	/**
	 * 將建立或輪換金鑰結果轉換為對外回應 {@link MailClientCreatedResource}。
	 *
	 * @param result 應用層建立 / 輪換結果
	 * @return 含一次性明文 API Key 之回應 Resource
	 */
	public MailClientCreatedResource toCreatedResource(MailClientCreatedResult result) {
		return new MailClientCreatedResource(
				toRetrievedResource(result.client()),
				result.rawApiKey()
		);
	}
}
