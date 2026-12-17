package com.example.demo.application.shared.exception;

/**
 * 應用層例外：上游系統 APP_ID 已存在（對應 HTTP 409）。
 */
public class MailClientAlreadyExistsException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public MailClientAlreadyExistsException(String appId) {
		super("上游系統設定已存在: appId=" + appId);
	}
}
