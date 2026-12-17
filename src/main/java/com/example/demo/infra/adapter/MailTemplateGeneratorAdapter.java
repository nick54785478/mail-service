package com.example.demo.infra.adapter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import com.example.demo.application.port.MailTemplateGeneratorPort;

import lombok.extern.slf4j.Slf4j;

/**
 * {@link MailTemplateGeneratorPort} 的 Thymeleaf 模板引擎適配器實作。
 *
 * <p>
 * 負責從 classpath 讀取 HTML 郵件模板（如 {@code email/base_layout.html}、{@code email/dlt_alert.html}），
 * 並透過 Thymeleaf {@link TemplateEngine} 注入變數渲染出最終 HTML 字串，同時提供多國語系（i18n）資源檔載入能力。
 * </p>
 */
@Slf4j
@Component
class MailTemplateGeneratorAdapter implements MailTemplateGeneratorPort {

	/**
	 * Thymeleaf 模板渲染引擎實例
	 */
	private static final TemplateEngine templateEngine = new TemplateEngine();

	/**
	 * 從 classpath 讀取 HTML 模板檔案內容。
	 *
	 * @param filePath 模板所在目錄路徑（例如 {@code "email"}）
	 * @param fileName 模板檔案名稱（可含或省略 {@code .html}）
	 * @return UTF-8 編碼的 HTML 模板原始字串
	 * @throws IOException 讀取模板資料流失敗時拋出
	 */
	public String readHtmlFile(String filePath, String fileName) throws IOException {
		InputStream inputStream = getResource(filePath, fileName);
		return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
	}

	/**
	 * 從輸入資料流讀取 HTML 模板內容。
	 *
	 * @param inputStream 模板檔案資料流
	 * @return UTF-8 編碼的 HTML 模板原始字串
	 * @throws IOException 讀取資料流失敗時拋出
	 */
	public String readHtmlFile(InputStream inputStream) throws IOException {
		return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
	}

	/**
	 * 使用 Thymeleaf 將模板參數套入 HTML 字串。
	 *
	 * @param htmlString 原始 HTML 模板字串
	 * @param params     模板變數對應表（Key 為變數名稱，Value 為替換內容）
	 * @return 渲染完成的 HTML 字串
	 */
	public String parseHtmlString(String htmlString, Map<String, Object> params) {
		Context context = new Context();
		context.setVariables(params);
		return templateEngine.process(htmlString, context);
	}

	/**
	 * 讀取指定路徑之 HTML 模板並套入變數產生標準 HTML 郵件內容。
	 *
	 * @param filePath 模板所在目錄路徑
	 * @param fileName 模板檔案名稱
	 * @param params   模板參數 Map
	 * @return 渲染後的 HTML 字串；若讀取或渲染失敗則回傳 {@code null}
	 */
	@Override
	public String generateStandardHtmlContent(String filePath, String fileName, Map<String, Object> params) {
		try {
			String htmlString = readHtmlFile(filePath, fileName);
			return parseHtmlString(htmlString, params);
		} catch (Exception e) {
			log.error("轉換範本發生錯誤，拋出例外", e);
			return null;
		}
	}

	/**
	 * 根據給定的地區語言（{@link Locale}），載入 {@code i18n/messages} 多國語系鍵值並合併至資料 Map。
	 *
	 * @param locale 地區語言設定
	 * @param data   目標資料 Map（將寫入多語系標籤鍵值）
	 * @return 合併多國語系訊息後的資料 Map
	 */
	public Map<String, Object> putHeaderForLanguage(Locale locale, Map<String, Object> data) {
		ResourceBundle.Control control = ResourceBundle.Control.getControl(ResourceBundle.Control.FORMAT_DEFAULT);
		// 依語系載入 i18n/messages_zh_TW.properties、messages_en_US.properties 等資源檔
		ResourceBundle resourceBundle = ResourceBundle.getBundle("i18n/messages", locale, control);

		Enumeration<String> keys = resourceBundle.getKeys();
		while (keys.hasMoreElements()) {
			String key = keys.nextElement();
			Object value = resourceBundle.getObject(key);
			data.put(key, value);
		}
		log.info("取得後端語系配置檔:{} ", data);
		return data;
	}

	/**
	 * 根據語系代碼載入對應的多國語系資料。
	 *
	 * @param language 語系代碼（例如 {@code "zh-tw"}、{@code "zh-cn"}，預設回退 {@code en-US}）
	 * @param data     語系資料 Map
	 * @return 合併多語系內容後的資料 Map
	 */
	public Map<String, Object> generateLocalizedContent(String language, Map<String, Object> data) {
		Locale locale = getLocale(language);
		return putHeaderForLanguage(locale, data);
	}

	/**
	 * 將語系字串代碼轉換為 {@link Locale} 實例。
	 *
	 * @param language 語系代碼
	 * @return 對應之 {@link Locale}
	 */
	private static Locale getLocale(String language) {
		switch (StringUtils.defaultString(language)) {
		case "zh-tw":
			return Locale.TAIWAN;
		case "zh-cn":
			return Locale.CHINA;
		default:
			return Locale.US;
		}
	}

	/**
	 * 從 classpath 取得模板檔案的 {@link InputStream}。
	 *
	 * @param filePath 檔案目錄路徑
	 * @param fileName 檔案名稱（可省略 {@code .html} 副檔名）
	 * @return 對應資源之資料流，若找不到則回傳 {@code null}
	 */
	public InputStream getResource(String filePath, String fileName) {
		String url = assemblePath(filePath, fileName);
		return MailTemplateGeneratorAdapter.class.getResourceAsStream(url);
	}

	/**
	 * 組合標準化的 classpath HTML 資源路徑（自動清理多餘斜線並補齊開頭 {@code /} 與結尾 {@code .html}）。
	 *
	 * @param segments 路徑片段（不限數量）
	 * @return 組合後的標準路徑字串
	 */
	private String assemblePath(String... segments) {
		String joined = Arrays.stream(segments).filter(Objects::nonNull)
				.map(s -> s.replaceAll("^/+", "").replaceAll("/+$", "")).filter(s -> !s.isEmpty())
				.collect(Collectors.joining("/"));
		if (!joined.startsWith("/")) {
			joined = "/" + joined;
		}
		if (!joined.endsWith(".html")) {
			joined += ".html";
		}
		return joined;
	}
}
