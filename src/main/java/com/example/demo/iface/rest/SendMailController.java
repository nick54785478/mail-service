package com.example.demo.iface.rest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.application.service.MailApplicationService;
import com.example.demo.application.shared.command.PublishAndSendMailCommand;
import com.example.demo.application.shared.command.PublishBatchMailCommand;
import com.example.demo.application.shared.dto.MailBatchAcceptedResult;
import com.example.demo.iface.assembler.MailResourceAssembler;
import com.example.demo.iface.resource.in.PublishAndSendMailResource;
import com.example.demo.iface.resource.in.PublishBatchMailResource;
import com.example.demo.iface.resource.out.MailBatchAcceptedResource;
import com.example.demo.iface.resource.out.MailSentResource;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.AllArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Tag(name = "郵件發送 API", description = "提供寄送郵件與業務整合相關功能")
@RestController
@AllArgsConstructor
@RequestMapping("/api/v1/mail")
public class SendMailController {

	private final MailApplicationService applicationService;
	private final MailResourceAssembler assembler;

	@Operation(summary = "發送非同步郵件", description = "接收發信請求，依來源系統治理策略驗證權限與優先級上限後，透過 Outbox Pattern 非同步拋轉至對應優先級 Topic。")
	@ApiResponse(responseCode = "200", description = "請求已成功收受", 
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "400", description = "請求參數驗證失敗", 
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "401", description = "直連 API Key 缺失或驗證失敗", 
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "403", description = "上游系統未註冊（嚴格模式）或已停權（Kill Switch）", 
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "429", description = "請求頻率超過限流配額（附帶 Retry-After Header）", 
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@PostMapping("")
	public Mono<ResponseEntity<MailSentResource>> sendMail(
			@Parameter(description = "來源系統識別碼（用於治理策略、優先級權限與多租戶限流）", example = "auth-service")
			@RequestHeader(value = "X-App-Id", required = false, defaultValue = "default") String appId,
			@Parameter(description = "直連模式 API Key（若該系統未設定金鑰或經由 Gateway 驗證則免填）")
			@RequestHeader(value = "X-Api-Key", required = false) String apiKey,
			@Valid @RequestBody PublishAndSendMailResource resource) {
		return Mono.fromCallable(() -> {
			PublishAndSendMailCommand command = assembler.toCommand(resource, appId, apiKey);
			applicationService.publishSentMailEvent(command);
			return new ResponseEntity<>(new MailSentResource("200", "寄信成功!"), HttpStatus.OK);
		}).subscribeOn(Schedulers.boundedElastic());
	}

	@Operation(summary = "批次發送非同步郵件 (P3-A)", description = "單次最多收受 100 筆寄信項目，單次驗證與限流後批次寫入 Outbox。批次最高優先級上限為 NORMAL（不搶佔 HIGH 通道）。")
	@ApiResponse(responseCode = "200", description = "批次請求已成功收受",
		content = @Content(schema = @Schema(implementation = MailBatchAcceptedResource.class)))
	@ApiResponse(responseCode = "400", description = "請求參數驗證失敗（如清單為空或超過 100 筆）",
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "401", description = "直連 API Key 缺失或驗證失敗",
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "403", description = "上游系統未註冊或已停權",
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "429", description = "來源系統配額超限",
		content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@PostMapping("/batch")
	public Mono<ResponseEntity<MailBatchAcceptedResource>> sendBatchMail(
			@Parameter(description = "來源系統識別碼", example = "marketing-service")
			@RequestHeader(value = "X-App-Id", required = false, defaultValue = "default") String appId,
			@Parameter(description = "直連模式 API Key")
			@RequestHeader(value = "X-Api-Key", required = false) String apiKey,
			@Valid @RequestBody PublishBatchMailResource resource) {
		return Mono.fromCallable(() -> {
			PublishBatchMailCommand command = assembler.toBatchCommand(resource, appId, apiKey);
			MailBatchAcceptedResult result = applicationService.publishBatchMailEvents(command);
			return ResponseEntity.ok(assembler.toBatchAcceptedResource(result));
		}).subscribeOn(Schedulers.boundedElastic());
	}
}
