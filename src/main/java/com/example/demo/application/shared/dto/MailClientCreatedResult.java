package com.example.demo.application.shared.dto;

/**
 * 上游系統建立或輪換金鑰之結果載體（Pure Data Carrier）。
 *
 * <p>
 * {@code rawApiKey} 僅於建立或輪換當次回傳，資料庫不保存明文金鑰。
 * </p>
 *
 * @param client    上游系統治理設定結果
 * @param rawApiKey 一次性明文 API Key（未申請配發時為 {@code null}）
 */
public record MailClientCreatedResult(
		MailClientGottenResult client,
		String rawApiKey
) {}
