package com.example.demo.application.service;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.MailClientManagerPort;
import com.example.demo.application.port.SecretEncoderPort;
import com.example.demo.application.shared.command.CreateMailClientCommand;
import com.example.demo.application.shared.command.UpdateMailClientCommand;
import com.example.demo.application.shared.dto.MailClientCreatedResult;
import com.example.demo.application.shared.dto.MailClientGottenResult;
import com.example.demo.application.shared.exception.MailClientAlreadyExistsException;
import com.example.demo.application.shared.exception.MailClientNotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 上游系統治理設定（{@code MAIL_CLIENT_CONFIG}）應用服務（Application Service）。
 *
 * <p>
 * 負責編排上游系統的開通註冊、查詢、資料更新、緊急停權（Kill Switch）、直連 API Key 產生/輪換與刪除流程。
 * 本服務位於 Application Layer，僅透過 {@link MailClientManagerPort} 操作持久化與快取失效，不依賴 JPA 或 Redis 細節。
 * </p>
 *
 * <p>
 * 安全準則：
 * <ul>
 * <li>直連 API Key 採 {@link SecureRandom} 產生 256-bit 隨機金鑰（格式 {@code mk_<Base64URL>}）。</li>
 * <li>資料庫僅保存 SHA-256 Hex 雜湊值，明文金鑰僅於建立或輪換當次回傳一次。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class MailClientConfigApplicationService {

	/**
	 * 直連 API Key 前綴識別
	 */
	private static final String API_KEY_PREFIX = "mk_";

	/**
	 * 上游系統治理設定持久化與快取管理 Port
	 */
	private final MailClientManagerPort mailClientManagerPort;

	/**
	 * 密鑰產生與雜湊加密 Port
	 */
	private final SecretEncoderPort secretEncoderPort;

	/**
	 * 註冊並開通新的上游系統（無 Gateway 架構下一律強制配發一次性 API Key 並存儲 SHA-256 雜湊）。
	 *
	 * @param command 建立上游系統的命令物件
	 * @return 建立結果（含系統設定與一次性明文 {@code rawApiKey}）
	 * @throws MailClientAlreadyExistsException 當指定的 {@code appId} 已存在時拋出
	 */
	public MailClientCreatedResult createClient(CreateMailClientCommand command) {
		if (mailClientManagerPort.existsByAppId(command.appId())) {
			throw new MailClientAlreadyExistsException(command.appId());
		}

		// 強制配發 256-bit 隨機 API Key 並僅儲存單向雜湊值（詳見 ADR-003）
		String rawApiKey = secretEncoderPort.generateRawSecret(API_KEY_PREFIX);
		String apiKeyHash = secretEncoderPort.encode(rawApiKey);

		MailClientGottenResult saved = mailClientManagerPort.create(command, apiKeyHash);
		log.info("[MailClientConfig] 已開通上游系統 appId={}, maxPriority={}, hasApiKey={}",
				saved.appId(), saved.maxPriority(), saved.hasApiKey());
		return new MailClientCreatedResult(saved, rawApiKey);
	}

	/**
	 * 查詢全部已註冊的上游系統設定清單（依 {@code appId} 排序）。
	 *
	 * @return 上游系統治理設定結果列表
	 */
	@Transactional(readOnly = true)
	public List<MailClientGottenResult> listClients() {
		return mailClientManagerPort.findAll();
	}

	/**
	 * 依 {@code appId} 查詢單一上游系統設定。
	 *
	 * @param appId 上游系統唯一識別碼
	 * @return 對應之上游系統治理設定結果
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	@Transactional(readOnly = true)
	public MailClientGottenResult getClient(String appId) {
		return mailClientManagerPort.findByAppId(appId)
				.orElseThrow(() -> new MailClientNotFoundException(appId));
	}

	/**
	 * 更新指定上游系統的基本設定（名稱、聯絡信箱、核准最高優先級、專屬限流配額與啟用狀態）。
	 *
	 * <p>
	 * 此操作不影響既有 API Key 雜湊值，並由底層 Adapter 同步清除對應 Redis 快取。
	 * </p>
	 *
	 * @param appId   上游系統唯一識別碼
	 * @param command 更新命令物件
	 * @return 更新後的上游系統治理設定結果
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	public MailClientGottenResult updateClient(String appId, UpdateMailClientCommand command) {
		ensureExists(appId);
		MailClientGottenResult updated = mailClientManagerPort.update(appId, command);
		log.info("[MailClientConfig] 已更新上游系統 appId={}, maxPriority={}, enabled={}",
				updated.appId(), updated.maxPriority(), updated.enabled());
		return updated;
	}

	/**
	 * 緊急開關（Kill Switch）：快速啟用或停權指定上游系統。
	 *
	 * <p>
	 * 異動後立即清除 Redis 快取，讓停權或恢復於秒級生效，無需重啟服務。
	 * </p>
	 *
	 * @param appId   上游系統唯一識別碼
	 * @param enabled {@code true} 表示啟用；{@code false} 表示立即停權
	 * @return 狀態切換後的上游系統治理設定結果
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	public MailClientGottenResult toggleClientStatus(String appId, boolean enabled) {
		ensureExists(appId);
		MailClientGottenResult updated = mailClientManagerPort.updateEnabled(appId, enabled);
		log.warn("[MailClientConfig] 切換系統狀態 appId={}, enabled={}", appId, enabled);
		return updated;
	}

	/**
	 * 輪換指定上游系統的直連 API Key。
	 *
	 * <p>
	 * 產生全新 256-bit 隨機金鑰並覆蓋原有雜湊值（舊 Key 立即失效）；新明文 Key 僅於本次回應提供。
	 * </p>
	 *
	 * @param appId 上游系統唯一識別碼
	 * @return 輪換結果（含更新後設定與一次性新明文 {@code rawApiKey}）
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	public MailClientCreatedResult rotateApiKey(String appId) {
		ensureExists(appId);
		String rawApiKey = secretEncoderPort.generateRawSecret(API_KEY_PREFIX);
		String apiKeyHash = secretEncoderPort.encode(rawApiKey);
		MailClientGottenResult updated = mailClientManagerPort.updateApiKeyHash(appId, apiKeyHash);
		log.warn("[MailClientConfig] 已輪換 API Key, appId={}", appId);
		return new MailClientCreatedResult(updated, rawApiKey);
	}

	/**
	 * 刪除指定上游系統設定並同步清除 Redis 快取。
	 *
	 * @param appId 上游系統唯一識別碼
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	public void deleteClient(String appId) {
		ensureExists(appId);
		mailClientManagerPort.deleteByAppId(appId);
		log.warn("[MailClientConfig] 已刪除上游系統設定 appId={}", appId);
	}

	/**
	 * 檢核指定 {@code appId} 是否存在，若不存在則拋出 {@link MailClientNotFoundException}。
	 *
	 * @param appId 上游系統唯一識別碼
	 */
	private void ensureExists(String appId) {
		if (!mailClientManagerPort.existsByAppId(appId)) {
			throw new MailClientNotFoundException(appId);
		}
	}
}
