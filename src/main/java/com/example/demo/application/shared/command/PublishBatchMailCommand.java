package com.example.demo.application.shared.command;

import java.util.List;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 批次發布非同步寄信事件之應用層命令物件（P3-A）。
 *
 * @param clientId 來源系統識別碼（對應 {@code X-App-Id}）
 * @param apiKey   直連模式 API Key 明文（對應 {@code X-Api-Key}）
 * @param items    單次批次寄信項目清單（上限 100 筆）
 */
public record PublishBatchMailCommand(
		String clientId,
		String apiKey,
		List<BatchMailItem> items
) {

	public PublishBatchMailCommand {
		if (clientId == null || clientId.isBlank()) {
			clientId = "default";
		}
		items = items != null ? List.copyOf(items) : List.of();
	}

	/**
	 * 單筆批次寄信項目。
	 */
	public record BatchMailItem(
			String email,
			String subject,
			String content,
			String targetId,
			MailPriority priority
	) {
		public BatchMailItem {
			if (priority == null) {
				priority = MailPriority.BULK;
			}
		}
	}
}
