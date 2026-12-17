package com.example.demo.config.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.example.demo.config.interceptor.AdminApiKeyInterceptor;

import lombok.RequiredArgsConstructor;

/**
 * Web MVC 配置類：註冊管理端 API 之 {@link AdminApiKeyInterceptor}。
 */
@Configuration
@RequiredArgsConstructor
public class WebMvcConfiguration implements WebMvcConfigurer {

	private final AdminApiKeyInterceptor adminApiKeyInterceptor;

	/**
	 * 註冊 {@code X-Admin-Key} 攔截器，保護 {@code /api/v1/mail-clients/**} 所有維護端點。
	 *
	 * @param registry Spring MVC 攔截器註冊表
	 */
	@Override
	public void addInterceptors(InterceptorRegistry registry) {
		registry.addInterceptor(adminApiKeyInterceptor)
				.addPathPatterns("/api/v1/mail-clients", "/api/v1/mail-clients/**");
	}
}
