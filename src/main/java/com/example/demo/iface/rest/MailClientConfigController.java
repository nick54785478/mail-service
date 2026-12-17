package com.example.demo.iface.rest;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.application.service.MailClientConfigApplicationService;
import com.example.demo.application.shared.command.CreateMailClientCommand;
import com.example.demo.application.shared.command.UpdateMailClientCommand;
import com.example.demo.application.shared.dto.MailClientCreatedResult;
import com.example.demo.application.shared.dto.MailClientGottenResult;
import com.example.demo.config.config.OpenApiConfiguration;
import com.example.demo.iface.assembler.MailClientResourceAssembler;
import com.example.demo.iface.resource.out.MailSentResource;
import com.example.demo.iface.resource.in.CreateMailClientResource;
import com.example.demo.iface.resource.in.ToggleMailClientStatusResource;
import com.example.demo.iface.resource.in.UpdateMailClientResource;
import com.example.demo.iface.resource.out.MailClientCreatedResource;
import com.example.demo.iface.resource.out.MailClientRetrievedResource;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/**
 * 上游系統治理維護 REST Controller（Presentation Layer Inbound Adapter）。
 *
 * <p>
 * 接收外部 HTTP 請求並透過 {@link MailClientResourceAssembler} 完成防腐轉換後，
 * 委派給 {@link MailClientConfigApplicationService} 執行實際業務操作。
 * </p>
 */
@Tag(name = "上游系統治理 API", description = "管理申請接入之上游系統配額、最高優先級、直連金鑰與緊急停權 (MAIL_CLIENT_CONFIG)，需攜帶 X-Admin-Key Header")
@SecurityRequirement(name = OpenApiConfiguration.ADMIN_API_KEY_SCHEME)
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/mail-clients")
public class MailClientConfigController {

	private final MailClientConfigApplicationService clientConfigService;
	private final MailClientResourceAssembler assembler;

	@Operation(summary = "註冊 / 開通上游系統", description = "新增上游系統治理設定；若 generateApiKey=true 將於本次回應配發一次性明文 API Key。")
	@ApiResponse(responseCode = "201", description = "開通成功",
			content = @Content(schema = @Schema(implementation = MailClientCreatedResource.class)))
	@ApiResponse(responseCode = "400", description = "請求參數驗證失敗",
			content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@ApiResponse(responseCode = "409", description = "APP_ID 已存在",
			content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@PostMapping
	public ResponseEntity<MailClientCreatedResource> createClient(
			@Valid @RequestBody CreateMailClientResource resource) {
		CreateMailClientCommand command = assembler.toCreateCommand(resource);
		MailClientCreatedResult result = clientConfigService.createClient(command);
		return ResponseEntity.status(HttpStatus.CREATED)
				.body(assembler.toCreatedResource(result));
	}

	@Operation(summary = "查詢全部上游系統設定", description = "依 APP_ID 排序回傳所有已登記的上游系統治理規則。")
	@ApiResponse(responseCode = "200", description = "查詢成功")
	@GetMapping
	public ResponseEntity<List<MailClientRetrievedResource>> listClients() {
		List<MailClientGottenResult> results = clientConfigService.listClients();
		return ResponseEntity.ok(assembler.toRetrievedResources(results));
	}

	@Operation(summary = "查詢單一上游系統設定", description = "依 APP_ID 查詢該系統之最高優先級、限流配額與啟用狀態。")
	@ApiResponse(responseCode = "200", description = "查詢成功",
			content = @Content(schema = @Schema(implementation = MailClientRetrievedResource.class)))
	@ApiResponse(responseCode = "404", description = "查無該 APP_ID",
			content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@GetMapping("/{appId}")
	public ResponseEntity<MailClientRetrievedResource> getClient(
			@Parameter(description = "上游系統唯一識別碼", example = "auth-service")
			@PathVariable String appId) {
		MailClientGottenResult result = clientConfigService.getClient(appId);
		return ResponseEntity.ok(assembler.toRetrievedResource(result));
	}

	@Operation(summary = "更新上游系統設定", description = "更新系統名稱、負責信箱、核准最高優先級、專屬限流配額與啟用狀態，並同步清除 Redis 快取。")
	@ApiResponse(responseCode = "200", description = "更新成功",
			content = @Content(schema = @Schema(implementation = MailClientRetrievedResource.class)))
	@ApiResponse(responseCode = "404", description = "查無該 APP_ID",
			content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@PutMapping("/{appId}")
	public ResponseEntity<MailClientRetrievedResource> updateClient(
			@Parameter(description = "上游系統唯一識別碼", example = "auth-service")
			@PathVariable String appId,
			@Valid @RequestBody UpdateMailClientResource resource) {
		UpdateMailClientCommand command = assembler.toUpdateCommand(resource);
		MailClientGottenResult updated = clientConfigService.updateClient(appId, command);
		return ResponseEntity.ok(assembler.toRetrievedResource(updated));
	}

	@Operation(summary = "緊急開關 (Kill Switch)", description = "快速啟用或停權指定上游系統，立即清除快取生效。")
	@ApiResponse(responseCode = "200", description = "狀態切換成功",
			content = @Content(schema = @Schema(implementation = MailClientRetrievedResource.class)))
	@ApiResponse(responseCode = "404", description = "查無該 APP_ID",
			content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@PatchMapping("/{appId}/status")
	public ResponseEntity<MailClientRetrievedResource> toggleStatus(
			@Parameter(description = "上游系統唯一識別碼", example = "auth-service")
			@PathVariable String appId,
			@Valid @RequestBody ToggleMailClientStatusResource resource) {
		MailClientGottenResult updated = clientConfigService.toggleClientStatus(appId, resource.enabled());
		return ResponseEntity.ok(assembler.toRetrievedResource(updated));
	}

	@Operation(summary = "輪換直連 API Key", description = "重新配發直連用 API Key（舊 Key 立即失效，新明文 Key 僅於本次回應提供）。")
	@ApiResponse(responseCode = "200", description = "輪換成功",
			content = @Content(schema = @Schema(implementation = MailClientCreatedResource.class)))
	@ApiResponse(responseCode = "404", description = "查無該 APP_ID",
			content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@PostMapping("/{appId}/rotate-api-key")
	public ResponseEntity<MailClientCreatedResource> rotateApiKey(
			@Parameter(description = "上游系統唯一識別碼", example = "auth-service")
			@PathVariable String appId) {
		MailClientCreatedResult result = clientConfigService.rotateApiKey(appId);
		return ResponseEntity.ok(assembler.toCreatedResource(result));
	}

	@Operation(summary = "刪除上游系統設定", description = "移除指定上游系統之治理設定並清除 Redis 快取。")
	@ApiResponse(responseCode = "204", description = "刪除成功")
	@ApiResponse(responseCode = "404", description = "查無該 APP_ID",
			content = @Content(schema = @Schema(implementation = MailSentResource.class)))
	@DeleteMapping("/{appId}")
	public ResponseEntity<Void> deleteClient(
			@Parameter(description = "上游系統唯一識別碼", example = "auth-service")
			@PathVariable String appId) {
		clientConfigService.deleteClient(appId);
		return ResponseEntity.noContent().build();
	}
}
