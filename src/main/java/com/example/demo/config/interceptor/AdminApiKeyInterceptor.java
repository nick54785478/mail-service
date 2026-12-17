package com.example.demo.config.interceptor;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import com.example.demo.application.port.SecretEncoderPort;
import com.example.demo.application.shared.exception.MailClientUnauthorizedException;
import com.example.demo.config.properties.MailAdminProperties;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 管理端 API（{@code /api/v1/mail-clients/**}）輕量級 {@code X-Admin-Key} 驗證攔截器。
 *
 * <p>
 * 透過 {@link SecretEncoderPort} 執行常數時間比對驗證：
 * <ul>
 * <li>若 {@code mail.admin.api-key} 以 {@code sha256:} 開頭，直接比對雜湊密文（推薦正式環境使用）。</li>
 * <li>若為開發環境明文設定，先經 {@link SecretEncoderPort#encode(String)} 雜湊後再執行常數時間比對。</li>
 * </ul>
 * 驗證失敗時拋出 {@link MailClientUnauthorizedException}，由 {@code GlobalRestExceptionHandler} 回傳 {@code 401}。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminApiKeyInterceptor implements HandlerInterceptor {

	/**
	 * 管理員驗證請求 Header 名稱
	 */
	public static final String ADMIN_KEY_HEADER = "X-Admin-Key";

	private static final String SHA256_PREFIX = "sha256:";

	private final MailAdminProperties properties;
	private final SecretEncoderPort secretEncoderPort;

	/**
	 * 於進入管理端 Controller 前檢核 {@code X-Admin-Key}。
	 *
	 * @param request  HTTP 請求
	 * @param response HTTP 回應
	 * @param handler  目標處理器
	 * @return {@code true} 表示通過驗證
	 * @throws MailClientUnauthorizedException 當未提供或提供錯誤的 {@code X-Admin-Key} 時拋出
	 */
	@Override
	public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
		if (!properties.isEnabled()) {
			return true;
		}

		// 放行 CORS 預檢請求
		if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
			return true;
		}

		String configuredKey = properties.getApiKey();
		if (configuredKey == null || configuredKey.isBlank()) {
			log.error("[AdminAuth] 系統未配置 mail.admin.api-key，拒絕所有管理 API 存取");
			throw new MailClientUnauthorizedException("管理員金鑰尚未配置");
		}

		String providedKey = request.getHeader(ADMIN_KEY_HEADER);
		if (providedKey == null || providedKey.isBlank()) {
			log.warn("[AdminAuth] 缺少 {} Header，拒絕存取: {} {}", ADMIN_KEY_HEADER, request.getMethod(), request.getRequestURI());
			throw new MailClientUnauthorizedException("缺少管理員驗證 Header (" + ADMIN_KEY_HEADER + ")");
		}

		// 支援設定檔存放預先加密之 sha256:<hash> 密文或開發期明文
		String expectedEncoded = configuredKey.trim().startsWith(SHA256_PREFIX)
				? configuredKey.trim()
				: secretEncoderPort.encode(configuredKey.trim());

		if (!secretEncoderPort.matches(providedKey, expectedEncoded)) {
			log.warn("[AdminAuth] {} 驗證失敗，拒絕存取: {} {}", ADMIN_KEY_HEADER, request.getMethod(), request.getRequestURI());
			throw new MailClientUnauthorizedException("管理員金鑰 (" + ADMIN_KEY_HEADER + ") 驗證失敗");
		}

		return true;
	}
}
