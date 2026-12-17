package com.example.demo.application.shared.exception;

/**
 * 應用層例外：直連模式之 API Key 缺失或驗證失敗（對應 HTTP 401）。
 */
public class MailClientUnauthorizedException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public MailClientUnauthorizedException(String message) {
		super(message);
	}
}
