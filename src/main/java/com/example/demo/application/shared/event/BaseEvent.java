package com.example.demo.application.shared.event;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * Event 基礎實體介面，此類包含通用的訊息識別符、目標代碼與排隊優先級排序值。
 */
public interface BaseEvent {

	/**
	 * 消息的唯一識別符
	 */
	String outboxMessageUuid();

	/**
	 * 外部業務目標代碼
	 */
	String targetId();

	/**
	 * Outbox 主表排隊優先級排序值（數值越小越優先，預設為 {@link MailPriority#NORMAL}）。
	 *
	 * @return 優先級排序值
	 */
	default int priorityRank() {
		return MailPriority.NORMAL.getRank();
	}
}
