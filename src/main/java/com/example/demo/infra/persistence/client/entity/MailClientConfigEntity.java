package com.example.demo.infra.persistence.client.entity;

import java.time.LocalDateTime;

import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import com.example.demo.application.shared.vo.MailPriority;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 上游系統接入治理表持久化實體（{@code MAIL_CLIENT_CONFIG}）。
 *
 * <p>
 * 記錄經申請審核通過的上游系統配發資訊，包含最高可用優先級、專屬限流配額、
 * 聯絡窗口、直連 API Key 雜湊與緊急停權開關（Kill Switch）。
 * </p>
 *
 * <p>
 * 設計原則：
 * <ul>
 * <li>實體本身不提供公開 Setter，所有欄位異動皆須透過語意化的行為方法
 * （{@link #updateProfile}、{@link #changeEnabled}、{@link #rotateApiKeyHash}）進行。</li>
 * <li>{@code apiKeyHash} 僅保存 SHA-256 Hex 雜湊值，絕不落地明文金鑰。</li>
 * <li>每次資料異動由外層 Adapter 同步清除對應 Redis 快取鍵 {@code mail:client-policy:{appId}}。</li>
 * </ul>
 * </p>
 */
@Getter
@Entity
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "MAIL_CLIENT_CONFIG")
@EntityListeners(AuditingEntityListener.class)
public class MailClientConfigEntity {

	/**
	 * 上游系統唯一識別碼（申請審核通過時配發，對應 X-App-Id Header）
	 */
	@Id
	@Column(name = "APP_ID", nullable = false, length = 64)
	private String appId;

	/**
	 * 強制配發之直連 API Key 雜湊值（64 碼 SHA-256 Hex，絕不存明文）
	 */
	@Column(name = "API_KEY_HASH", nullable = false, length = 128)
	private String apiKeyHash;

	/**
	 * 系統顯示名稱
	 */
	@Column(name = "APP_NAME", nullable = false, length = 100)
	private String appName;

	/**
	 * 負責團隊聯絡信箱（異常暴衝或 DLT 告警聯絡窗口）
	 */
	@Column(name = "OWNER_EMAIL", nullable = false, length = 150)
	private String ownerEmail;

	/**
	 * 核准的最高可用優先級（HIGH / NORMAL / BULK）
	 */
	@Enumerated(EnumType.STRING)
	@Column(name = "MAX_PRIORITY", nullable = false, length = 16)
	private MailPriority maxPriority;

	/**
	 * 專屬限流配額（null 時回退全域預設值）
	 */
	@Column(name = "RATE_LIMIT_MAX_REQUESTS")
	private Integer rateLimitMaxRequests;

	/**
	 * 專屬限流視窗秒數（null 時回退全域預設值）
	 */
	@Column(name = "RATE_LIMIT_WINDOW_SECONDS")
	private Long rateLimitWindowSeconds;

	/**
	 * 緊急開關（Kill Switch）：false 時立即停權拒絕該系統所有發信請求
	 */
	@Column(name = "ENABLED", nullable = false)
	private boolean enabled;

	/**
	 * 建立時間（JPA Auditing 自動帶入）
	 */
	@CreatedDate
	@Column(name = "CREATED_AT", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	/**
	 * 最後異動時間（JPA Auditing 自動更新）
	 */
	@LastModifiedDate
	@Column(name = "UPDATED_AT", nullable = false)
	private LocalDateTime updatedAt;

	/**
	 * 更新上游系統的基本治理設定。
	 *
	 * <p>
	 * 此方法不會影響既有的 {@link #apiKeyHash}；若需變更金鑰請呼叫 {@link #rotateApiKeyHash(String)}。
	 * </p>
	 *
	 * @param appName                系統顯示名稱
	 * @param ownerEmail             負責團隊聯絡信箱
	 * @param maxPriority            核准的最高可用優先級（傳入 {@code null} 時預設為 {@link MailPriority#NORMAL}）
	 * @param rateLimitMaxRequests   專屬限流最大請求數（傳入 {@code null} 表示回退全域預設配額）
	 * @param rateLimitWindowSeconds 專屬限流時間視窗秒數（傳入 {@code null} 表示回退全域預設視窗）
	 * @param enabled                是否啟用（{@code false} 代表停權）
	 */
	public void updateProfile(String appName, String ownerEmail, MailPriority maxPriority,
			Integer rateLimitMaxRequests, Long rateLimitWindowSeconds, boolean enabled) {
		this.appName = appName;
		this.ownerEmail = ownerEmail;
		this.maxPriority = maxPriority != null ? maxPriority : MailPriority.NORMAL;
		this.rateLimitMaxRequests = rateLimitMaxRequests;
		this.rateLimitWindowSeconds = rateLimitWindowSeconds;
		this.enabled = enabled;
	}

	/**
	 * 切換上游系統的緊急開關（Kill Switch）。
	 *
	 * <p>
	 * 當上游系統出現異常暴衝或安全疑慮時，可快速設為 {@code false} 立即停權，不需重啟服務。
	 * </p>
	 *
	 * @param enabled {@code true} 表示啟用；{@code false} 表示停權
	 */
	public void changeEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	/**
	 * 輪換直連模式的 API Key 雜湊值。
	 *
	 * <p>
	 * 覆蓋原有 {@link #apiKeyHash} 後舊金鑰即刻失效；傳入值必須為已雜湊之 SHA-256 Hex 字串，不可傳入明文。
	 * </p>
	 *
	 * @param apiKeyHash 新配發 API Key 的 SHA-256 Hex 雜湊值
	 */
	public void rotateApiKeyHash(String apiKeyHash) {
		this.apiKeyHash = apiKeyHash;
	}
}
