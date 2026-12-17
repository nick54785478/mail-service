package com.example.demo.infra.adapter;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.EventIdempotentHelperPort;
import com.example.demo.application.shared.event.BaseEvent;
import com.example.demo.infra.persistence.idempotent.repository.EventIdempotentLogRepository;

import lombok.AllArgsConstructor;

/**
 * {@link EventIdempotentHelperPort} 的資料庫原子寫入適配器實作。
 *
 * <p>
 * 透過 {@code EVENT_IDEMPOTENT_LOG} 表的複合主鍵 {@code (EVENT_TYPE, UNIQUE_ID)}
 * 搭配 MySQL {@code INSERT IGNORE} 實作無競態條件的消費端冪等控制。
 * </p>
 */
@Component
@AllArgsConstructor
@Transactional(propagation = Propagation.REQUIRED, isolation = Isolation.DEFAULT, timeout = 3600, rollbackFor = Exception.class)
class EventIdempotentHelperAdapter implements EventIdempotentHelperPort {

	/**
	 * 消費冪等紀錄表 JPA Repository
	 */
	private final EventIdempotentLogRepository repository;

	/**
	 * 執行 Event 的原子冪等檢查與紀錄寫入。
	 *
	 * <p>
	 * 使用 {@code INSERT IGNORE} 依賴資料庫複合主鍵 {@code (EVENT_TYPE, UNIQUE_ID)} 原子性防重：
	 * <ul>
	 * <li>寫入成功（影響筆數 &gt; 0）：回傳 {@code true}，允許繼續消費；若後續業務失敗會隨外層交易一同 rollback。</li>
	 * <li>主鍵衝突（影響筆數 == 0）：回傳 {@code false}，略過重複事件且不污染外層交易。</li>
	 * </ul>
	 * </p>
	 *
	 * @param event 欲檢查冪等性的事件物件
	 * @return {@code true} 表示首次消費；{@code false} 表示重複事件應略過
	 */
	@Override
	public boolean handleIdempotency(BaseEvent event) {
		int inserted = repository.insertIgnore(
				event.getClass().getName(),
				event.outboxMessageUuid(),
				event.targetId()
		);
		return inserted > 0;
	}
}
