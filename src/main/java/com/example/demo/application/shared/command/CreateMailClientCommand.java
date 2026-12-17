package com.example.demo.application.shared.command;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 註冊 / 開通上游系統治理設定的命令物件。
 */
public record CreateMailClientCommand(
		String appId,
		String appName,
		String ownerEmail,
		MailPriority maxPriority,
		Integer rateLimitMaxRequests,
		Long rateLimitWindowSeconds,
		boolean generateApiKey
) {
	public CreateMailClientCommand {
		if (maxPriority == null) {
			maxPriority = MailPriority.NORMAL;
		}
	}
}
