package com.example.demo.application.shared.command;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 更新上游系統治理設定的命令物件。
 */
public record UpdateMailClientCommand(
		String appName,
		String ownerEmail,
		MailPriority maxPriority,
		Integer rateLimitMaxRequests,
		Long rateLimitWindowSeconds,
		boolean enabled
) {
	public UpdateMailClientCommand {
		if (maxPriority == null) {
			maxPriority = MailPriority.NORMAL;
		}
	}
}
