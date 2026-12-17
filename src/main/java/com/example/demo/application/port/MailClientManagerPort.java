package com.example.demo.application.port;

import java.util.List;
import java.util.Optional;

import com.example.demo.application.shared.command.CreateMailClientCommand;
import com.example.demo.application.shared.command.UpdateMailClientCommand;
import com.example.demo.application.shared.dto.MailClientGottenResult;

/**
 * 上游系統治理設定管理介面（Mail Client Manager Port）。
 *
 * <p>
 * 負責隔離 {@code MAIL_CLIENT_CONFIG} 的資料庫讀寫與 Redis 快取失效邏輯，
 * 讓 Application Layer 不依賴 JPA 或 Redis 實作細節。
 * </p>
 */
public interface MailClientManagerPort {

	/**
	 * 依上游系統唯一識別碼查詢治理設定。
	 *
	 * @param appId 上游系統識別碼（對應 {@code X-App-Id}）
	 * @return 對應的上游系統設定 DTO；若不存在則回傳 {@link Optional#empty()}
	 */
	Optional<MailClientGottenResult> findByAppId(String appId);

	/**
	 * 查詢全部已註冊的上游系統治理設定清單（依 {@code appId} 遞增排序）。
	 *
	 * @return 上游系統設定 DTO 列表
	 */
	List<MailClientGottenResult> findAll();

	/**
	 * 檢查指定的 {@code appId} 是否已存在。
	 *
	 * @param appId 上游系統識別碼
	 * @return {@code true} 表示已存在；{@code false} 表示尚未註冊
	 */
	boolean existsByAppId(String appId);

	/**
	 * 新增上游系統治理設定並清除對應快取。
	 *
	 * @param command    建立上游系統的命令物件
	 * @param apiKeyHash 直連 API Key 的 SHA-256 Hex 雜湊值（若不配發金鑰則為 {@code null}）
	 * @return 持久化後的上游系統設定 DTO
	 */
	MailClientGottenResult create(CreateMailClientCommand command, String apiKeyHash);

	/**
	 * 更新指定上游系統的基本設定（不影響既有的 API Key 雜湊）並清除對應快取。
	 *
	 * @param appId   上游系統識別碼
	 * @param command 更新命令物件
	 * @return 更新後的上游系統設定 DTO
	 */
	MailClientGottenResult update(String appId, UpdateMailClientCommand command);

	/**
	 * 切換上游系統的緊急開關（Kill Switch）並清除對應快取。
	 *
	 * @param appId   上游系統識別碼
	 * @param enabled {@code true} 表示啟用；{@code false} 表示立即停權
	 * @return 更新後的上游系統設定 DTO
	 */
	MailClientGottenResult updateEnabled(String appId, boolean enabled);

	/**
	 * 輪換指定上游系統的直連 API Key 雜湊值並清除對應快取。
	 *
	 * @param appId      上游系統識別碼
	 * @param apiKeyHash 新配發 API Key 的 SHA-256 Hex 雜湊值（不可傳入明文）
	 * @return 更新後的上游系統設定 DTO
	 */
	MailClientGottenResult updateApiKeyHash(String appId, String apiKeyHash);

	/**
	 * 刪除指定上游系統的治理設定並清除對應快取。
	 *
	 * @param appId 上游系統識別碼
	 */
	void deleteByAppId(String appId);
}
