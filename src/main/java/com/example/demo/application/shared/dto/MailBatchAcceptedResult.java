package com.example.demo.application.shared.dto;

import com.example.demo.application.shared.vo.MailPriority;

/**
 * 批次寄信請求收受結果載體（Pure Data Carrier）。
 *
 * @param acceptedCount     成功寫入 Outbox 的總筆數
 * @param effectivePriority 該批次最高生效之優先級（批次上限為 {@link MailPriority#NORMAL}）
 */
public record MailBatchAcceptedResult(
		int acceptedCount,
		MailPriority effectivePriority
) {}
