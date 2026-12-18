package com.example.demo.iface.resource.in;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

/**
 * 批次發送非同步郵件之請求載體（Pure Data Carrier，單次上限 100 筆）。
 */
@Schema(description = "批次發送郵件請求資料模型 (Resource，單次上限 100 筆)")
public record PublishBatchMailResource(

		@NotEmpty(message = "批次寄信清單不可為空")
		@Size(min = 1, max = 100, message = "單次批次寄信筆數須介於 1 至 100 筆之間")
		@Schema(description = "批次寄信項目清單（1 ~ 100 筆）", requiredMode = Schema.RequiredMode.REQUIRED)
		List<@Valid PublishAndSendMailResource> items
) {}
