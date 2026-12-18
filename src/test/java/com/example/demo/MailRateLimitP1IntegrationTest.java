package com.example.demo;

import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * P1 限流補強整合測試（真實 Spring MVC + MailApplicationService + Redis Lua Script + GlobalRestExceptionHandler）。
 *
 * <p>
 * 驗證真實 HTTP 請求觸發「來源系統配額超限 ({@code 429-CLIENT-QUOTA})」與
 * 「單一收件人防刷超限 ({@code 429-RECIPIENT-FLOOD})」時，能回傳正確的 HTTP 429、
 * 語意化錯誤碼以及 {@code Retry-After} / {@code X-RateLimit-Limit} / {@code X-RateLimit-Remaining} Header。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
		"mail.rate-limit.enabled=true",
		"mail.rate-limit.fail-open=false",
		"mail.rate-limit.client.max-requests=3",
		"mail.rate-limit.client.window-seconds=60",
		"mail.rate-limit.recipient.max-requests=2",
		"mail.rate-limit.recipient.window-seconds=60",
		"mail.client-policy.strict-mode=false",
		"mail.admin.init-sample-clients=false"
})
class MailRateLimitP1IntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private StringRedisTemplate stringRedisTemplate;

	private String testAppId;
	private String testEmail1;
	private String testEmail2;
	private String testEmail3;

	@BeforeEach
	void setUp() {
		String suffix = UUID.randomUUID().toString().substring(0, 8);
		testAppId = "p1-it-app-" + suffix;
		testEmail1 = "rcpt1-" + suffix + "@example.com";
		testEmail2 = "rcpt2-" + suffix + "@example.com";
		testEmail3 = "rcpt3-" + suffix + "@example.com";
	}

	@AfterEach
	void tearDown() {
		// 清理測試寫入的 Redis 限流與策略防穿透 Key
		stringRedisTemplate.delete("mail:rate-limit:client:" + testAppId);
		stringRedisTemplate.delete("mail:rate-limit:rcpt:" + testEmail1);
		stringRedisTemplate.delete("mail:rate-limit:rcpt:" + testEmail2);
		stringRedisTemplate.delete("mail:rate-limit:rcpt:" + testEmail3);
		stringRedisTemplate.delete("mail:client-policy:" + testAppId);
	}

	/**
	 * Feature: P1 限流語意錯誤碼與標準 RateLimit Header 整合驗證
	 * Scenario: 單一收件人短時間內發信超過上限時回傳 429-RECIPIENT-FLOOD
	 *   Given client 配額為 3 次/60s，recipient 防刷上限為 2 封/60s
	 *   When 對同一收件人連續呼叫 POST /api/v1/mail 3 次
	 *   Then 前 2 次應回傳 200 OK，第 3 次應回傳 429 Too Many Requests、
	 *        code="429-RECIPIENT-FLOOD" 以及 X-RateLimit-Limit=2、X-RateLimit-Remaining=0、Retry-After Header
	 */
	@Test
	void shouldReturn429RecipientFloodWithStandardHeaders() throws Exception {
		// 第 1、2 次：成功
		performSendMail(testAppId, testEmail1).andExpect(status().isOk());
		performSendMail(testAppId, testEmail1).andExpect(status().isOk());

		// 第 3 次：觸發收件人防刷限流 (limit=2)
		performSendMail(testAppId, testEmail1)
				.andExpect(status().isTooManyRequests())
				.andExpect(header().string("Retry-After", notNullValue()))
				.andExpect(header().string("X-RateLimit-Limit", "2"))
				.andExpect(header().string("X-RateLimit-Remaining", "0"))
				.andExpect(jsonPath("$.code").value("429-RECIPIENT-FLOOD"));
	}

	/**
	 * Feature: P1 限流語意錯誤碼與標準 RateLimit Header 整合驗證
	 * Scenario: 來源系統總配額超過上限時回傳 429-CLIENT-QUOTA
	 *   Given client 配額為 3 次/60s，recipient 防刷上限為 2 封/60s
	 *   When 同一來源系統對不同收件人連續呼叫 POST /api/v1/mail 4 次
	 *   Then 前 3 次應回傳 200 OK，第 4 次應回傳 429 Too Many Requests、
	 *        code="429-CLIENT-QUOTA" 以及 X-RateLimit-Limit=3、X-RateLimit-Remaining=0、Retry-After Header
	 */
	@Test
	void shouldReturn429ClientQuotaWithStandardHeaders() throws Exception {
		// 前 3 次寄給不同收件人：均未觸發收件人防刷，消耗 client 配額 3/3
		performSendMail(testAppId, testEmail1).andExpect(status().isOk());
		performSendMail(testAppId, testEmail2).andExpect(status().isOk());
		performSendMail(testAppId, testEmail3).andExpect(status().isOk());

		// 第 4 次：觸發來源系統配額限流 (limit=3)
		performSendMail(testAppId, testEmail2)
				.andExpect(status().isTooManyRequests())
				.andExpect(header().string("Retry-After", notNullValue()))
				.andExpect(header().string("X-RateLimit-Limit", "3"))
				.andExpect(header().string("X-RateLimit-Remaining", "0"))
				.andExpect(jsonPath("$.code").value("429-CLIENT-QUOTA"));
	}

	private ResultActions performSendMail(String appId, String email) throws Exception {
		String body = """
				{
				  "email": "%s",
				  "subject": "P1 限流整合測試",
				  "content": "<p>Test P1</p>",
				  "targetId": "P1-IT-001"
				}
				""".formatted(email);

		MvcResult asyncResult = mockMvc.perform(post("/api/v1/mail")
						.header("X-App-Id", appId)
						.contentType(MediaType.APPLICATION_JSON)
						.content(body))
				.andExpect(request().asyncStarted())
				.andReturn();

		return mockMvc.perform(asyncDispatch(asyncResult));
	}
}
