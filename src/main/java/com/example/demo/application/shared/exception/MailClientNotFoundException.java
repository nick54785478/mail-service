package com.example.demo.application.shared.exception;

/**
 * 應用層例外：查無指定之上游系統設定（對應 HTTP 404）。
 */
public class MailClientNotFoundException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public MailClientNotFoundException(String appId) {
		super("找不到上游系統設定: appId=" + appId);
	}
}
