package com.example.demo.iface.resource.in;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;

/**
 * 切換上游系統緊急開關（Kill Switch）之請求載體（Pure Data Carrier）。
 */
@Schema(description = "上游系統緊急開關（Kill Switch）請求 (Resource)")
public record ToggleMailClientStatusResource(

		@NotNull(message = "啟用狀態不可為空")
		@Schema(description = "true=啟用；false=立即停權", example = "false", requiredMode = Schema.RequiredMode.REQUIRED)
		Boolean enabled
) {}
