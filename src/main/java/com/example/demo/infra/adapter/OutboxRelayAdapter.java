package com.example.demo.infra.adapter;

import java.util.Date;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.example.demo.application.port.OutboxRelayPort;
import com.example.demo.application.shared.dto.OutboxRelayTask;
import com.example.demo.infra.persistence.outbox.entity.OutboxMessage;
import com.example.demo.infra.persistence.outbox.entity.OutboxMessageHistory;
import com.example.demo.infra.persistence.outbox.repository.OutboxMessageHistoryRepository;
import com.example.demo.infra.persistence.outbox.repository.OutboxMessageRepository;
import com.example.demo.infra.persistence.outbox.vo.OutboxStatus;

import lombok.RequiredArgsConstructor;

/**
 * {@link OutboxRelayPort} 的 JPA 適配器實作。
 *
 * <p>
 * 負責與 {@code OUTBOX_MESSAGE}（主表）及 {@code OUTBOX_MESSAGE_HISTORY}（歷史歸檔表）互動，
 * 提供優先級排序 + {@code FOR UPDATE SKIP LOCKED} 批次撈取、重試次數遞增與 Archive-after-publish 封存清理。
 * </p>
 */
@Component
@RequiredArgsConstructor
public class OutboxRelayAdapter implements OutboxRelayPort {

	/**
	 * Outbox 主表 JPA Repository
	 */
	private final OutboxMessageRepository outboxMessageRepository;

	/**
	 * Outbox 歷史歸檔表 JPA Repository
	 */
	private final OutboxMessageHistoryRepository outboxMessageHistoryRepository;

	/**
	 * 撈取待轉發之 Outbox 任務（依 {@code PRIORITY ASC, OCCURRED_AT ASC} 排序並套用 {@code SKIP LOCKED}）。
	 *
	 * @param delayMillis 延遲讀取緩衝時間（毫秒），避免讀取到尚未提交之交易紀錄
	 * @param limit       最大撈取筆數（目前底層固定上限 500 筆）
	 * @return 待轉發之 {@link OutboxRelayTask} 列表
	 */
	@Override
	public List<OutboxRelayTask> fetchPendingTasks(long delayMillis, int limit) {
		Date timeout = new Date(System.currentTimeMillis() - delayMillis);
		// limit 由 Repository 的 Top500 查詢控制
		List<OutboxMessage> messages = outboxMessageRepository
				.findTop500ByStatusAndOccurredAtBeforeOrderByPriorityAscOccurredAtAsc(OutboxStatus.INITIAL, timeout);

		return messages.stream()
				.map(msg -> new OutboxRelayTask(
						msg.getUuid(),
						msg.getTopic(),
						msg.getBody(),
						msg.getRetryCount() != null ? msg.getRetryCount() : 0))
				.collect(Collectors.toList());
	}

	/**
	 * 將超過重試上限的任務標記為 {@code FAILED}，搬移至歷史表並自刪除主表紀錄。
	 *
	 * @param tasks  失敗任務列表
	 * @param reason 失敗原因說明
	 */
	@Override
	public void markAsFailedAndArchive(List<OutboxRelayTask> tasks, String reason) {
		if (tasks.isEmpty()) return;
		List<String> uuids = tasks.stream().map(OutboxRelayTask::uuid).collect(Collectors.toList());
		List<OutboxMessage> messages = outboxMessageRepository.findAllByUuidIn(uuids);

		List<OutboxMessageHistory> historyList = messages.stream().map(msg -> {
			msg.fail(reason);
			return OutboxMessageHistory.from(msg, null);
		}).collect(Collectors.toList());

		outboxMessageHistoryRepository.saveAll(historyList);
		outboxMessageRepository.deleteAll(messages);
	}

	/**
	 * 將成功取得 Broker ACK 的任務標記為 {@code SENT}，搬移至歷史表並自刪除主表紀錄。
	 *
	 * @param tasks 成功發布的任務列表
	 */
	@Override
	public void markAsSentAndArchive(List<OutboxRelayTask> tasks) {
		if (tasks.isEmpty()) return;
		List<String> uuids = tasks.stream().map(OutboxRelayTask::uuid).collect(Collectors.toList());
		List<OutboxMessage> messages = outboxMessageRepository.findAllByUuidIn(uuids);

		List<OutboxMessageHistory> historyList = messages.stream().map(msg -> {
			return OutboxMessageHistory.from(msg, OutboxStatus.SENT);
		}).collect(Collectors.toList());

		outboxMessageHistoryRepository.saveAll(historyList);
		outboxMessageRepository.deleteAll(messages);
	}

	/**
	 * 批次遞增發布失敗任務的 {@code retryCount} 並保留於主表待下次排程補償。
	 *
	 * @param tasks 發布失敗待重試的任務列表
	 */
	@Override
	public void incrementRetryCount(List<OutboxRelayTask> tasks) {
		if (tasks.isEmpty()) return;
		List<String> uuids = tasks.stream().map(OutboxRelayTask::uuid).collect(Collectors.toList());
		List<OutboxMessage> messages = outboxMessageRepository.findAllByUuidIn(uuids);
		messages.forEach(OutboxMessage::increaseRetry);
		outboxMessageRepository.saveAll(messages);
	}
}
