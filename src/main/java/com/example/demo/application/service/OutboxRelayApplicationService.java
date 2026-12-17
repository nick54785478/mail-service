package com.example.demo.application.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.EventPublisherPort;
import com.example.demo.application.port.OutboxRelayPort;
import com.example.demo.application.shared.command.PublishEventCommand;
import com.example.demo.application.shared.dto.OutboxRelayTask;

import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Outbox 轉發補償應用服務（Application Service）。
 *
 * <p>
 * 負責協調 {@link OutboxRelayPort} 與 {@link EventPublisherPort}，將持久化於 Outbox 主表的待發送事件
 * 轉發至底層訊息佇列（Message Broker）。
 * </p>
 *
 * <p>
 * 核心設計特性：
 * <ul>
 * <li><b>多節點無鎖競爭</b>：方法運行於資料庫交易內，搭配 Infra 層 {@code FOR UPDATE SKIP LOCKED}，
 * 讓多節點水平擴展時自動跳過已被其他節點鎖定的紀錄，不重複投遞。</li>
 * <li><b>逐筆失敗隔離</b>：逐筆呼叫 {@link EventPublisherPort#publish(PublishEventCommand)} 並等待 Broker ACK，
 * 單筆失敗僅遞增該筆 {@code retryCount}，不影響同批次其他已成功事件歸檔。</li>
 * <li><b>Archive-after-publish</b>：成功（{@code SENT}）或達重試上限（{@code FAILED}）之紀錄立即搬移至歷史表並自刪除主表，
 * 維持主表極致輕量與輪詢效能。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
@AllArgsConstructor
public class OutboxRelayApplicationService {

	/**
	 * Outbox 主表撈取、重試遞增與歷史歸檔 Port
	 */
	private final OutboxRelayPort outboxRelayPort;

	/**
	 * 事件發布至 Message Broker 的 Port（實作端需確認 Broker ACK）
	 */
	private final EventPublisherPort eventPublisherPort;

	/**
	 * 執行一次 Outbox 批次掃描、逐筆轉發與狀態歸檔作業。
	 *
	 * <p>
	 * 處理流程：
	 * <ol>
	 * <li>撈取最多 500 筆狀態為 {@code INITIAL} 且建立超過 {@code delayMillis} 的待發送任務。</li>
	 * <li>若任務已達 {@code maxRetry}，直接歸類為 {@code FAILED} 準備歸檔。</li>
	 * <li>其餘任務逐筆發布至 Broker：成功者歸類為 {@code SENT} 準備歸檔；失敗者歸類為待重試並遞增 {@code retryCount}。</li>
	 * <li>最後統一批次寫回資料庫（更新重試次數、歸檔歷史表並刪除主表紀錄）。</li>
	 * </ol>
	 * </p>
	 *
	 * @param maxRetry    單筆事件允許的最大重試次數（超過即標記 {@code FAILED} 並歸檔）
	 * @param delayMillis 延遲讀取緩衝時間（毫秒），避免撈取到尚未完全提交之交易紀錄
	 */
	@Transactional
	public void processOutboxRelay(int maxRetry, long delayMillis) {
		List<OutboxRelayTask> tasks = outboxRelayPort.fetchPendingTasks(delayMillis, 500);

		if (tasks.isEmpty()) {
			return;
		}

		List<OutboxRelayTask> toUpdate = new ArrayList<>();        // 發布失敗，留存主表並遞增 retryCount
		List<OutboxRelayTask> toArchiveFailed = new ArrayList<>(); // 達重試上限，轉入歷史表(FAILED)並刪除主表
		List<OutboxRelayTask> toArchiveSent = new ArrayList<>();   // 發布成功，轉入歷史表(SENT)並刪除主表

		for (OutboxRelayTask task : tasks) {
			// 超過最大重試次數 → 標記 FAILED 並搬移至歷史表
			if (task.retryCount() >= maxRetry) {
				toArchiveFailed.add(task);
				continue;
			}

			// 逐筆發送並等待 Broker ACK，隔離單筆失敗不影響同批次其他事件
			try {
				eventPublisherPort.publish(buildPublishCommand(task));
				toArchiveSent.add(task);
			} catch (Exception ex) {
				log.error("[Outbox-Relay] 事件發布失敗，將於下次排程補償。uuid={}, topic={}", task.uuid(), task.topic(), ex);
				toUpdate.add(task);
			}
		}

		// 統一批次更新資料庫狀態（減少 DB 往返次數）
		if (!toUpdate.isEmpty()) {
			outboxRelayPort.incrementRetryCount(toUpdate);
		}
		if (!toArchiveFailed.isEmpty()) {
			outboxRelayPort.markAsFailedAndArchive(toArchiveFailed, "Retry limit exceeded");
		}
		if (!toArchiveSent.isEmpty()) {
			outboxRelayPort.markAsSentAndArchive(toArchiveSent);
		}

		int processedCount = toArchiveFailed.size() + toArchiveSent.size();
		if (processedCount > 0) {
			log.info("[Outbox-Relay] 完成轉發並清除，處理筆數={}（成功={}, 失敗歸檔={}, 待重試={}）",
					processedCount, toArchiveSent.size(), toArchiveFailed.size(), toUpdate.size());
		}
	}

	/**
	 * 將單筆 Outbox 任務組裝為事件發布命令物件。
	 *
	 * @param task 待發布的 Outbox 任務 DTO
	 * @return 對應的 {@link PublishEventCommand}（分區索引預設為 {@code null}，由 Broker 決定）
	 */
	private PublishEventCommand buildPublishCommand(OutboxRelayTask task) {
		return new PublishEventCommand(
				task.topic(),
				null,
				task.body()
		);
	}
}
