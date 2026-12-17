package com.example.demo.application.shared.exception;

/**
 * 應用層例外：上游系統已停權（Kill Switch）或在嚴格模式下尚未註冊（對應 HTTP 403）。
 */
public class MailClientDisabledException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public MailClientDisabledException(String message) {
		super(message);
	}
}
