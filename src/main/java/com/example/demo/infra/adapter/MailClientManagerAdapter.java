package com.example.demo.infra.adapter;

import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.MailClientManagerPort;
import com.example.demo.application.shared.command.CreateMailClientCommand;
import com.example.demo.application.shared.command.UpdateMailClientCommand;
import com.example.demo.application.shared.dto.MailClientGottenResult;
import com.example.demo.application.shared.exception.MailClientNotFoundException;
import com.example.demo.infra.persistence.client.entity.MailClientConfigEntity;
import com.example.demo.infra.persistence.client.repository.MailClientConfigRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link MailClientManagerPort} 的基礎設施適配器實作（JPA + Redis 快取失效）。
 *
 * <p>
 * 職責：
 * <ul>
 * <li>透過 {@link MailClientConfigRepository} 對 {@code MAIL_CLIENT_CONFIG} 執行持久化讀寫。</li>
 * <li>於每次寫入、更新、停權、金鑰輪換或刪除後，主動清除對應的 Redis 快取（{@code mail:client-policy:{appId}}），
 * 確保執行期寄信流程（{@link CachedMailClientPolicyResolverAdapter}）能即時套用最新治理規則。</li>
 * <li>將持久化實體轉換為不含敏感雜湊欄位的 {@link MailClientGottenResult} 回傳給 Application Layer。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
class MailClientManagerAdapter implements MailClientManagerPort {

	/**
	 * Redis 上游系統治理策略快取 Key 前綴（與 {@link CachedMailClientPolicyResolverAdapter} 共用）
	 */
	static final String POLICY_CACHE_KEY_PREFIX = "mail:client-policy:";

	/**
	 * 上游系統治理表 JPA Repository
	 */
	private final MailClientConfigRepository repository;

	/**
	 * Redis 字串操作模板（用於資料異動時主動清除快取）
	 */
	private final StringRedisTemplate stringRedisTemplate;

	/**
	 * 依 {@code appId} 從資料庫查詢上游系統治理設定。
	 *
	 * @param appId 上游系統唯一識別碼
	 * @return 對應之查詢結果 DTO；若不存在則回傳 {@link Optional#empty()}
	 */
	@Override
	public Optional<MailClientGottenResult> findByAppId(String appId) {
		return repository.findById(appId).map(this::toResult);
	}

	/**
	 * 查詢全部上游系統治理設定（依 {@code appId} 遞增排序）。
	 *
	 * @return 上游系統治理設定列表
	 */
	@Override
	public List<MailClientGottenResult> findAll() {
		return repository.findAll(Sort.by(Sort.Direction.ASC, "appId")).stream()
				.map(this::toResult)
				.toList();
	}

	/**
	 * 檢查指定 {@code appId} 是否已存在於資料庫。
	 *
	 * @param appId 上游系統唯一識別碼
	 * @return {@code true} 表示已存在；{@code false} 表示不存在
	 */
	@Override
	public boolean existsByAppId(String appId) {
		return repository.existsById(appId);
	}

	/**
	 * 新增上游系統治理設定並立即清除可能殘留的防穿透快取（{@code __NOT_FOUND__}）。
	 *
	 * @param command    建立上游系統的命令物件
	 * @param apiKeyHash 直連 API Key 的 SHA-256 Hex 雜湊值（可為 {@code null}）
	 * @return 持久化後的查詢結果 DTO
	 */
	@Override
	public MailClientGottenResult create(CreateMailClientCommand command, String apiKeyHash) {
		MailClientConfigEntity entity = MailClientConfigEntity.builder()
				.appId(command.appId())
				.apiKeyHash(apiKeyHash)
				.appName(command.appName())
				.ownerEmail(command.ownerEmail())
				.maxPriority(command.maxPriority())
				.rateLimitMaxRequests(command.rateLimitMaxRequests())
				.rateLimitWindowSeconds(command.rateLimitWindowSeconds())
				.enabled(true)
				.build();
		MailClientConfigEntity saved = repository.saveAndFlush(entity);
		evictCache(saved.getAppId());
		return toResult(saved);
	}

	/**
	 * 更新指定上游系統的基本設定並清除對應 Redis 快取。
	 *
	 * @param appId   上游系統唯一識別碼
	 * @param command 更新命令物件
	 * @return 更新後的查詢結果 DTO
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	@Override
	public MailClientGottenResult update(String appId, UpdateMailClientCommand command) {
		MailClientConfigEntity entity = repository.findById(appId)
				.orElseThrow(() -> new MailClientNotFoundException(appId));
		entity.updateProfile(
				command.appName(),
				command.ownerEmail(),
				command.maxPriority(),
				command.rateLimitMaxRequests(),
				command.rateLimitWindowSeconds(),
				command.enabled()
		);
		MailClientConfigEntity saved = repository.saveAndFlush(entity);
		evictCache(appId);
		return toResult(saved);
	}

	/**
	 * 切換上游系統的緊急開關（Kill Switch）並清除對應 Redis 快取，確保停權立即生效。
	 *
	 * @param appId   上游系統唯一識別碼
	 * @param enabled {@code true} 表示啟用；{@code false} 表示立即停權
	 * @return 更新後的查詢結果 DTO
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	@Override
	public MailClientGottenResult updateEnabled(String appId, boolean enabled) {
		MailClientConfigEntity entity = repository.findById(appId)
				.orElseThrow(() -> new MailClientNotFoundException(appId));
		entity.changeEnabled(enabled);
		MailClientConfigEntity saved = repository.saveAndFlush(entity);
		evictCache(appId);
		return toResult(saved);
	}

	/**
	 * 輪換直連模式的 API Key 雜湊值並清除對應 Redis 快取，使舊金鑰立即失效。
	 *
	 * @param appId      上游系統唯一識別碼
	 * @param apiKeyHash 新配發 API Key 的 SHA-256 Hex 雜湊值
	 * @return 更新後的查詢結果 DTO
	 * @throws MailClientNotFoundException 當查無指定 {@code appId} 時拋出
	 */
	@Override
	public MailClientGottenResult updateApiKeyHash(String appId, String apiKeyHash) {
		MailClientConfigEntity entity = repository.findById(appId)
				.orElseThrow(() -> new MailClientNotFoundException(appId));
		entity.rotateApiKeyHash(apiKeyHash);
		MailClientConfigEntity saved = repository.saveAndFlush(entity);
		evictCache(appId);
		return toResult(saved);
	}

	/**
	 * 刪除指定上游系統設定並同步清除 Redis 快取。
	 *
	 * @param appId 上游系統唯一識別碼
	 */
	@Override
	public void deleteByAppId(String appId) {
		repository.deleteById(appId);
		repository.flush();
		evictCache(appId);
	}

	/**
	 * 主動刪除指定 {@code appId} 的 Redis 策略快取。
	 *
	 * <p>
	 * 若 Redis 暫時不可用僅記錄警告日誌，不回滾資料庫異動（待快取自然 TTL 過期）。
	 * </p>
	 *
	 * @param appId 上游系統唯一識別碼
	 */
	private void evictCache(String appId) {
		try {
			stringRedisTemplate.delete(POLICY_CACHE_KEY_PREFIX + appId);
		} catch (Exception ex) {
			log.warn("[MailClientConfig] 清除 Redis 快取失敗（不影響 DB 寫入），appId={}", appId, ex);
		}
	}

	/**
	 * 將持久化實體轉換為應用層 {@link MailClientGottenResult}（遮蔽 {@code apiKeyHash}，僅回傳 {@code hasApiKey}）。
	 *
	 * @param entity 上游系統治理表實體
	 * @return 應用層查詢結果 DTO
	 */
	private MailClientGottenResult toResult(MailClientConfigEntity entity) {
		return new MailClientGottenResult(
				entity.getAppId(),
				entity.getAppName(),
				entity.getOwnerEmail(),
				entity.getMaxPriority(),
				entity.getRateLimitMaxRequests(),
				entity.getRateLimitWindowSeconds(),
				entity.isEnabled(),
				entity.getApiKeyHash() != null && !entity.getApiKeyHash().isBlank(),
				entity.getCreatedAt(),
				entity.getUpdatedAt()
		);
	}
}
