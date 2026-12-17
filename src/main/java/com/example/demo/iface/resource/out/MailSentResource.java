package com.example.demo.iface.resource.out;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 發送郵件與通用狀態回應載體（Pure Data Carrier）。
 */
@Schema(description = "發送郵件回應資料模型 (Resource)")
public record MailSentResource(
		@Schema(description = "狀態碼", example = "200") String code,
		@Schema(description = "狀態訊息", example = "寄信成功!") String message
) {}
