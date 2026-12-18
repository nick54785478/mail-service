package com.example.demo.iface.exception;

import java.util.stream.Collectors;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.example.demo.application.shared.exception.MailClientAlreadyExistsException;
import com.example.demo.application.shared.exception.MailClientDisabledException;
import com.example.demo.application.shared.exception.MailClientNotFoundException;
import com.example.demo.application.shared.exception.MailClientUnauthorizedException;
import com.example.demo.application.shared.exception.MailRateLimitExceededException;
import com.example.demo.iface.resource.out.MailSentResource;

import lombok.extern.slf4j.Slf4j;

/**
 * REST API 全域例外處理器，統一處理請求參數驗證失敗等錯誤回應。
 */
@Slf4j
@RestControllerAdvice
public class GlobalRestExceptionHandler {

	@ExceptionHandler(MethodArgumentNotValidException.class)
	public ResponseEntity<MailSentResource> handleValidationException(MethodArgumentNotValidException ex) {
		String errorMessage = ex.getBindingResult().getFieldErrors().stream()
				.map(error -> error.getField() + ": " + error.getDefaultMessage())
				.collect(Collectors.joining("; "));
		log.warn("API 請求參數驗證失敗: {}", errorMessage);
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new MailSentResource("400", errorMessage));
	}

	@ExceptionHandler(MailRateLimitExceededException.class)
	public ResponseEntity<MailSentResource> handleRateLimitExceededException(MailRateLimitExceededException ex) {
		log.warn("API 觸發限流: code={}, message={}, limit={}, remaining={}, retryAfter={}s",
				ex.getErrorCode(), ex.getMessage(), ex.getLimit(), ex.getRemaining(), ex.getRetryAfterSeconds());
		return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
				.header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()))
				.header("X-RateLimit-Limit", String.valueOf(ex.getLimit()))
				.header("X-RateLimit-Remaining", String.valueOf(ex.getRemaining()))
				.body(new MailSentResource(ex.getErrorCode(), ex.getMessage()));
	}

	@ExceptionHandler(MailClientNotFoundException.class)
	public ResponseEntity<MailSentResource> handleMailClientNotFound(MailClientNotFoundException ex) {
		log.warn("查詢上游系統失敗: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new MailSentResource("404", ex.getMessage()));
	}

	@ExceptionHandler(MailClientAlreadyExistsException.class)
	public ResponseEntity<MailSentResource> handleMailClientAlreadyExists(MailClientAlreadyExistsException ex) {
		log.warn("建立上游系統衝突: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new MailSentResource("409", ex.getMessage()));
	}

	@ExceptionHandler(MailClientUnauthorizedException.class)
	public ResponseEntity<MailSentResource> handleMailClientUnauthorized(MailClientUnauthorizedException ex) {
		log.warn("上游系統金鑰驗證失敗: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
				.body(new MailSentResource("401", ex.getMessage()));
	}

	@ExceptionHandler(MailClientDisabledException.class)
	public ResponseEntity<MailSentResource> handleMailClientDisabled(MailClientDisabledException ex) {
		log.warn("上游系統拒絕存取: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.FORBIDDEN)
				.body(new MailSentResource("403", ex.getMessage()));
	}
}
