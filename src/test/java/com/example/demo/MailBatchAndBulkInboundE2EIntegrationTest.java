package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.example.demo.application.shared.event.BulkMailInboundEvent;
import com.example.demo.infra.event.codec.EventJsonCodec;
import com.example.demo.infra.persistence.idempotent.entity.EventIdempotentLog;
import com.example.demo.infra.persistence.idempotent.repository.EventIdempotentLogRepository;

/**
 * P3 非同步削峰接入（P3-A 批次 API + P3-B Kafka 事件直連）真實端到端（E2E）整合測試。
 *
 * <p>
 * 連通真實 MySQL、Redis、Kafka（KRaft）與 Mailpit（SMTP），驗證：
 * <ul>
 * <li>P3-A：{@code POST /api/v1/mail/batch} 單次收受多筆、優先級天花板鎖定為 {@code NORMAL} 及空清單 400 驗證。</li>
 * <li>P3-B：上游直接投遞 JSON 至 {@code topic.mail.inbound.bulk}，由 {@code BulkInboundMailEventHandler}
 * 以 Pull-based 背壓拉取、寫入冪等表並完成實際寄信。</li>
 * </ul>
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
		"mail.client-policy.strict-mode=false",
		"mail.admin.init-sample-clients=false"
})
class MailBatchAndBulkInboundE2EIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private KafkaTemplate<String, String> kafkaTemplate;

	@Autowired
	private EventJsonCodec eventJsonCodec;

	@Autowired
	private EventIdempotentLogRepository idempotentLogRepository;

	@Autowired
	private StringRedisTemplate stringRedisTemplate;

	private String testAppId;

	@BeforeEach
	void setUp() {
		testAppId = "p3-e2e-app-" + UUID.randomUUID().toString().substring(0, 8);
	}

	@AfterEach
	void tearDown() {
		stringRedisTemplate.delete("mail:rate-limit:client:" + testAppId);
		stringRedisTemplate.delete("mail:client-policy:" + testAppId);
	}

	/**
	 * Feature: P3-A 批次寄信 API 端到端整合驗證
	 * Scenario: 單次送出 3 筆批次寄信請求（含請求 HIGH），系統應收受並將最高優先級鎖定為 NORMAL
	 *   Given 測試來源系統於寬鬆模式下呼叫 POST /api/v1/mail/batch
	 *   When 請求 Body 包含 3 筆合法寄信項目（含 priority=HIGH 與 BULK）
	 *   Then 應回傳 200 OK、acceptedCount=3 且 effectivePriority="NORMAL"（不搶佔 HIGH 通道）
	 */
	@Test
	void shouldAcceptBatchMailAndCapPriorityAtNormal() throws Exception {
		String body = """
				{
				  "items": [
				    { "email": "batch1@example.com", "subject": "[P3-E2E] Batch 1", "content": "<p>Item 1</p>", "targetId": "B1", "priority": "HIGH" },
				    { "email": "batch2@example.com", "subject": "[P3-E2E] Batch 2", "content": "<p>Item 2</p>", "targetId": "B2", "priority": "BULK" },
				    { "email": "batch3@example.com", "subject": "[P3-E2E] Batch 3", "content": "<p>Item 3</p>", "targetId": "B3" }
				  ]
				}
				""";

		MvcResult asyncResult = mockMvc.perform(post("/api/v1/mail/batch")
						.header("X-App-Id", testAppId)
						.contentType(MediaType.APPLICATION_JSON)
						.content(body))
				.andExpect(request().asyncStarted())
				.andReturn();

		mockMvc.perform(asyncDispatch(asyncResult))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.acceptedCount").value(3))
				.andExpect(jsonPath("$.effectivePriority").value("NORMAL"));
	}

	/**
	 * Feature: P3-A 批次寄信 API 參數驗證
	 * Scenario: 傳入空的批次清單時拒絕請求
	 *   Given 呼叫端送出 items 為空陣列的請求
	 *   When 呼叫 POST /api/v1/mail/batch
	 *   Then 應回傳 400 Bad Request
	 */
	@Test
	void shouldRejectEmptyBatchRequestWith400() throws Exception {
		mockMvc.perform(post("/api/v1/mail/batch")
						.header("X-App-Id", testAppId)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{ "items": [] }
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));
	}

	/**
	 * Feature: P3-B Kafka 事件直連（Pull-based 背壓）端到端整合驗證
	 * Scenario: 上游直接將 BulkMailInboundEvent 投遞至 topic.mail.inbound.bulk 並完成消費寄信
	 *   Given 上游直接透過 KafkaTemplate 送出一筆唯一的 BulkMailInboundEvent JSON 至 topic.mail.inbound.bulk
	 *   When BulkInboundMailEventHandler 消費該筆訊息
	 *   Then 應於 10 秒內完成冪等紀錄寫入（EVENT_IDEMPOTENT_LOG）並透過 Mailpit 寄出郵件
	 */
	@Test
	void shouldConsumeDirectBulkInboundEventAndRecordIdempotencyE2E() throws Exception {
		String uniqueUuid = UUID.randomUUID().toString();
		BulkMailInboundEvent event = new BulkMailInboundEvent(
				testAppId,
				"p3-kafka-e2e@example.com",
				"[P3-B E2E] Kafka 直連批次測試信",
				"<p>此信件經由 topic.mail.inbound.bulk Pull-based 背壓通道寄出。</p>",
				"KAFKA-E2E-001",
				uniqueUuid
		);

		String payload = eventJsonCodec.serialize(event);
		kafkaTemplate.send("topic.mail.inbound.bulk", payload).get();

		// 輪詢驗證 EVENT_IDEMPOTENT_LOG（代表 Consumer 已成功消費並完成寄信提交）
		boolean consumed = false;
		for (int i = 0; i < 20; i++) {
			List<EventIdempotentLog> logs = idempotentLogRepository.findByEventTypeAndUniqueKey(
					BulkMailInboundEvent.class.getName(), uniqueUuid);
			if (!logs.isEmpty()) {
				assertEquals("KAFKA-E2E-001", logs.get(0).getTargetId());
				consumed = true;
				break;
			}
			Thread.sleep(500);
		}

		assertTrue(consumed, "預期於 10 秒內完成 topic.mail.inbound.bulk 消費並寫入 EVENT_IDEMPOTENT_LOG");
	}
}
