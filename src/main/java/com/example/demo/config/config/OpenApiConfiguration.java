package com.example.demo.config.config;

import org.springframework.context.annotation.Configuration;

import com.example.demo.config.interceptor.AdminApiKeyInterceptor;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;

/**
 * OpenAPI / Swagger 全域配置類。
 *
 * <p>
 * 定義管理端 API 所使用的 {@code X-Admin-Key} Header 驗證方案，
 * 開發者可於 Swagger UI 右上角 Authorize 視窗輸入管理員金鑰直接測試維護端點。
 * </p>
 */
@Configuration
@OpenAPIDefinition(info = @Info(
		title = "Mail Module API",
		version = "v1",
		description = "事件驅動郵件發送模組（支援 Outbox Pattern、多優先級分流、Redis 限流與上游系統治理）"
))
@SecurityScheme(
		name = OpenApiConfiguration.ADMIN_API_KEY_SCHEME,
		type = SecuritySchemeType.APIKEY,
		in = SecuritySchemeIn.HEADER,
		paramName = AdminApiKeyInterceptor.ADMIN_KEY_HEADER,
		description = "管理員驗證金鑰（對應 application.properties 的 mail.admin.api-key）"
)
public class OpenApiConfiguration {

	/**
	 * OpenAPI SecurityScheme 識別名稱
	 */
	public static final String ADMIN_API_KEY_SCHEME = "AdminApiKey";
}
