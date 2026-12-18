package com.example.demo.iface.resource.out;

import com.example.demo.application.shared.vo.MailPriority;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 批次寄信回應載體（Pure Data Carrier）。
 */
@Schema(description = "批次發送郵件回應資料模型 (Resource)")
public record MailBatchAcceptedResource(
		@Schema(description = "狀態碼", example = "200")
		String code,

		@Schema(description = "狀態訊息", example = "批次寄信請求已收受")
		String message,

		@Schema(description = "成功寫入 Outbox 之總筆數", example = "50")
		int acceptedCount,

		@Schema(description = "該批次生效之最高優先級（批次最高僅允許 NORMAL，不搶佔 HIGH 通道）", example = "BULK")
		MailPriority effectivePriority
) {}
