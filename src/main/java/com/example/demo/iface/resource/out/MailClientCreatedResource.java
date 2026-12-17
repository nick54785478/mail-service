package com.example.demo.iface.resource.out;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 上游系統建立或輪換金鑰之回應載體（Pure Data Carrier，{@code apiKey} 僅於此次回傳）。
 */
@Schema(description = "上游系統建立 / 輪換金鑰回應 (Resource)")
public record MailClientCreatedResource(
		@Schema(description = "上游系統設定資料")
		MailClientRetrievedResource client,

		@Schema(description = "一次性回傳的直連 API Key 明文（未申請時為 null，系統不保存明文）", example = "mk_a1b2c3d4...")
		String apiKey
) {}
