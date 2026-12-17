package com.example.demo.application.shared.vo;

/**
 * 郵件發送優先級列舉。
 *
 * <p>
 * {@code rank} 數值越小代表優先級越高，對應資料庫 {@code PRIORITY} 欄位排序。
 * </p>
 */
public enum MailPriority {

	/**
	 * 高優先級：登入驗證碼 (OTP)、密碼重設、帳號安全告警
	 */
	HIGH(1),

	/**
	 * 一般優先級：訂單通知、審核通知、一般業務互動信（預設值）
	 */
	NORMAL(2),

	/**
	 * 批次低優先級：行銷電子報、活動推廣、批次統計報表
	 */
	BULK(3);

	private final int rank;

	MailPriority(int rank) {
		this.rank = rank;
	}

	public int getRank() {
		return rank;
	}

	/**
	 * 依據系統核准的最高優先級進行上限裁決（若請求優先級高於核准上限，則自動降級）。
	 *
	 * @param maxAllowed 該系統核准的最高優先級
	 * @return 裁決後的有效優先級
	 */
	public MailPriority capWith(MailPriority maxAllowed) {
		if (maxAllowed == null) {
			return this;
		}
		return this.rank < maxAllowed.rank ? maxAllowed : this;
	}
}
