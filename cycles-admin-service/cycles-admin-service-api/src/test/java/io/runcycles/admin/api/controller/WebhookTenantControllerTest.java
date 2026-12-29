package io.runcycles.admin.api.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.runcycles.admin.api.service.TerminalOwnerMutationGuard;
import io.runcycles.admin.api.service.WebhookService;
import io.runcycles.admin.data.exception.GovernanceException;
import io.runcycles.admin.data.repository.AuditRepository;
import io.runcycles.admin.data.repository.ApiKeyRepository;
import io.runcycles.admin.model.auth.ApiKeyValidationResponse;
import io.runcycles.admin.model.event.EventCategory;
import io.runcycles.admin.model.event.EventType;
import io.runcycles.admin.model.shared.ErrorCode;
import io.runcycles.admin.model.webhook.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import io.runcycles.admin.api.support.MetricsTestConfiguration;
import io.runcycles.admin.api.contract.ContractValidationConfig;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import redis.clients.jedis.JedisPool;

import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(WebhookTenantController.class)
@Import({MetricsTestConfiguration.class, ContractValidationConfig.class,
        io.runcycles.admin.api.service.WebhookCategoryBoundaryValidator.class})
class WebhookTenantControllerTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @MockitoBean private WebhookService webhookService;
    @MockitoBean private AuditRepository auditRepository;
    @MockitoBean private ApiKeyRepository apiKeyRepository;
    @MockitoBean private JedisPool jedisPool;
    @MockitoBean private TerminalOwnerMutationGuard mutationGuard;

    private void setupApiKeyAuth() {
        when(apiKeyRepository.validate("valid-api-key")).thenReturn(
                ApiKeyValidationResponse.builder()
                        .valid(true).tenantId("tenant-1").keyId("key_1")
                        .permissions(List.of("webhooks:read", "webhooks:write", "events:read")).build());
    }

    @Test
    void createWebhook_withValidTenantEventTypes_returns201() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .eventTypes(List.of(EventType.BUDGET_CREATED)).status(WebhookStatus.ACTIVE)
            .createdAt(Instant.now()).build();
        WebhookCreateResponse response = WebhookCreateResponse.builder()
            .subscription(sub).signingSecret("whsec_abc").build();
        when(webhookService.create(eq("tenant-1"), any())).thenReturn(response);

        mockMvc.perform(post("/v1/webhooks")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh\",\"event_types\":[\"budget.created\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.subscription.subscription_id").value("whsub_1"));

        verify(auditRepository).log(argThat(entry ->
                "createTenantWebhook".equals(entry.getOperation()) &&
                "tenant-1".equals(entry.getTenantId()) &&
                "key_1".equals(entry.getKeyId()) &&
                entry.getStatus() == 201));
    }

    @Test
    void createWebhook_withAdminOnlyEventType_returns400() throws Exception {
        setupApiKeyAuth();

        mockMvc.perform(post("/v1/webhooks")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh\",\"event_types\":[\"api_key.created\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    }

    // v0.1.25.50 (governance revision v0.1.25.38): event_categories must pass
    // the same tenant-accessible boundary as event_types on the tenant plane.
    // matchesEventType treats categories as an ADDITIVE union, so before this
    // check a tenant could smuggle admin-only event classes with one allowed
    // event_type plus an admin category.
    @Test
    void createWebhook_withAdminOnlyEventCategory_returns400() throws Exception {
        setupApiKeyAuth();

        mockMvc.perform(post("/v1/webhooks")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh\",\"event_types\":[\"budget.created\"],\"event_categories\":[\"api_key\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));

        verify(webhookService, never()).create(anyString(), any());
    }

    @Test
    void createWebhook_withTenantAccessibleEventCategories_returns201() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_cat").tenantId("tenant-1").url("https://example.com/wh")
            .eventTypes(List.of(EventType.BUDGET_CREATED)).status(WebhookStatus.ACTIVE)
            .createdAt(Instant.now()).build();
        WebhookCreateResponse response = WebhookCreateResponse.builder()
            .subscription(sub).signingSecret("whsec_abc").build();
        when(webhookService.create(eq("tenant-1"), any())).thenReturn(response);

        mockMvc.perform(post("/v1/webhooks")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh\",\"event_types\":[\"budget.created\"],\"event_categories\":[\"budget\",\"reservation\",\"tenant\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.subscription.subscription_id").value("whsub_cat"));
    }

    @Test
    void getWebhook_ownWebhook_returns200() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);

        mockMvc.perform(get("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subscription_id").value("whsub_1"));
    }

    @Test
    void getWebhook_otherTenantWebhook_returns404() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_other").tenantId("tenant-2").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_other")).thenReturn(sub);

        mockMvc.perform(get("/v1/webhooks/whsub_other")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("WEBHOOK_NOT_FOUND"));
    }

    @Test
    void deleteWebhook_ownWebhook_returns204() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);

        mockMvc.perform(delete("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isNoContent());

        verify(webhookService).delete("whsub_1");
        verify(auditRepository).log(argThat(entry ->
                "deleteTenantWebhook".equals(entry.getOperation()) &&
                "tenant-1".equals(entry.getTenantId()) &&
                "key_1".equals(entry.getKeyId()) &&
                entry.getStatus() == 204));
    }

    // v0.1.25.36 — Cascade Rule 2: delete on CLOSED-owner webhook → 409.
    @Test
    void deleteWebhook_closedTenant_returns409_tenantClosed() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.DISABLED).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);
        doThrow(new GovernanceException(ErrorCode.TENANT_CLOSED,
            "Tenant tenant-1 is closed; owned objects are read-only", 409))
            .when(mutationGuard).assertTenantOpen("tenant-1");

        mockMvc.perform(delete("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("TENANT_CLOSED"));

        verify(webhookService, never()).delete(anyString());
    }

    // v0.1.25.36 — Cascade Rule 2: test on CLOSED-owner webhook → 409.
    @Test
    void testWebhook_closedTenant_returns409_tenantClosed() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.DISABLED).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);
        doThrow(new GovernanceException(ErrorCode.TENANT_CLOSED,
            "Tenant tenant-1 is closed; owned objects are read-only", 409))
            .when(mutationGuard).assertTenantOpen("tenant-1");

        mockMvc.perform(post("/v1/webhooks/whsub_1/test")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("TENANT_CLOSED"));

        verify(webhookService, never()).test(anyString());
    }

    @Test
    void createWebhook_noApiKey_returns401() throws Exception {
        mockMvc.perform(post("/v1/webhooks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh\",\"event_types\":[\"budget.created\"]}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void updateWebhook_ownWebhook_returns200() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_1")).thenReturn(sub);
        WebhookSubscription updated = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh2")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.update(eq(sub), any())).thenReturn(updated);

        mockMvc.perform(patch("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subscription_id").value("whsub_1"));

        verify(auditRepository).log(argThat(entry ->
                "updateTenantWebhook".equals(entry.getOperation()) &&
                "tenant-1".equals(entry.getTenantId()) &&
                "key_1".equals(entry.getKeyId()) &&
                entry.getStatus() == 200));
    }

    @Test
    void updateWebhook_withAdminOnlyEventType_returns400() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_1")).thenReturn(sub);

        mockMvc.perform(patch("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"event_types\":[\"api_key.created\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    }

    // #209 finding 2: a status-only PATCH cannot reactivate a disabled tenant
    // offender that still holds admin-only selectors — the effective result
    // (stored ∪ request) is validated, not just the request arrays.
    @Test
    void updateWebhook_statusOnlyReactivation_ofStoredOffender_returns400() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .eventTypes(List.of(EventType.BUDGET_CREATED))
            .eventCategories(List.of(EventCategory.API_KEY)) // stored admin-only category
            .status(WebhookStatus.DISABLED).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_1")).thenReturn(sub);

        mockMvc.perform(patch("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACTIVE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));

        verify(webhookService, never()).update(any(WebhookSubscription.class), any());
    }

    @Test
    void updateWebhook_withAdminOnlyEventCategory_returns400() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_1")).thenReturn(sub);

        mockMvc.perform(patch("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"event_categories\":[\"policy\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));

        verify(webhookService, never()).update(any(WebhookSubscription.class), any());
    }

    @Test
    void updateWebhook_withTenantAccessibleEventCategory_returns200() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_1")).thenReturn(sub);
        when(webhookService.update(eq(sub), any())).thenReturn(sub);

        mockMvc.perform(patch("/v1/webhooks/whsub_1")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"event_categories\":[\"reservation\"]}"))
                .andExpect(status().isOk());
    }

    // The category boundary belongs to the tenant-plane ENDPOINT, not the
    // caller: admin-on-behalf-of PATCH through /v1/webhooks/* is bound by it
    // too (consistent with validateTenantEventTypes; admin categories are
    // managed via /v1/admin/webhooks/*).
    @Test
    void updateWebhook_withAdminKey_adminOnlyEventCategory_returns400() throws Exception {
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_1")).thenReturn(sub);

        mockMvc.perform(patch("/v1/webhooks/whsub_1")
                        .header("X-Admin-API-Key", "test-admin-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"event_categories\":[\"system\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));

        verify(webhookService, never()).update(any(WebhookSubscription.class), any());
    }

    @Test
    void updateWebhook_otherTenantWebhook_returns404() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_other").tenantId("tenant-2").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_other")).thenReturn(sub);

        mockMvc.perform(patch("/v1/webhooks/whsub_other")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh2\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void testWebhook_ownWebhook_returns200() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);
        WebhookTestResponse testResponse = WebhookTestResponse.builder()
            .success(true).responseStatus(200).build();
        when(webhookService.test("whsub_1")).thenReturn(testResponse);

        mockMvc.perform(post("/v1/webhooks/whsub_1/test")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(auditRepository).log(argThat(entry ->
                "testTenantWebhook".equals(entry.getOperation()) &&
                "tenant-1".equals(entry.getTenantId()) &&
                "key_1".equals(entry.getKeyId()) &&
                entry.getStatus() == 200));
    }

    @Test
    void testWebhook_otherTenantWebhook_returns404() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_other").tenantId("tenant-2").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_other")).thenReturn(sub);

        mockMvc.perform(post("/v1/webhooks/whsub_other/test")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isNotFound());
    }

    @Test
    void listDeliveries_ownWebhook_returns200() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);
        WebhookDeliveryListResponse deliveries = WebhookDeliveryListResponse.builder()
            .deliveries(List.of()).hasMore(false).build();
        when(webhookService.listDeliveries(eq("whsub_1"), any(), any(), any(), any(), anyInt()))
            .thenReturn(deliveries);

        mockMvc.perform(get("/v1/webhooks/whsub_1/deliveries")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveries").isArray());
    }

    @Test
    void listDeliveries_otherTenantWebhook_returns404() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_other").tenantId("tenant-2").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_other")).thenReturn(sub);

        mockMvc.perform(get("/v1/webhooks/whsub_other/deliveries")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isNotFound());
    }

    @Test
    void listWebhooks_clampsLimitTo100() throws Exception {
        setupApiKeyAuth();
        WebhookListResponse response = WebhookListResponse.builder()
            .subscriptions(List.of()).hasMore(false).build();
        when(webhookService.listTenantVisible(eq("tenant-1"), any(), any(), eq(100), any())).thenReturn(response);

        mockMvc.perform(get("/v1/webhooks")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("limit", "999"))
                .andExpect(status().isOk());

        verify(webhookService).listTenantVisible(eq("tenant-1"), any(), any(), eq(100), any());
    }

    @Test
    void listDeliveries_clampsLimitTo100() throws Exception {
        setupApiKeyAuth();
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_1").tenantId("tenant-1").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);
        WebhookDeliveryListResponse response = WebhookDeliveryListResponse.builder()
            .deliveries(List.of()).hasMore(false).build();
        when(webhookService.listDeliveries(eq("whsub_1"), any(), any(), any(), any(), eq(100)))
            .thenReturn(response);

        mockMvc.perform(get("/v1/webhooks/whsub_1/deliveries")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("limit", "999"))
                .andExpect(status().isOk());

        verify(webhookService).listDeliveries(eq("whsub_1"), any(), any(), any(), any(), eq(100));
    }

    @Test
    void listWebhooks_returns200() throws Exception {
        setupApiKeyAuth();
        WebhookListResponse response = WebhookListResponse.builder()
            .subscriptions(List.of()).hasMore(false).build();
        when(webhookService.listTenantVisible(eq("tenant-1"), any(), any(), anyInt(), any())).thenReturn(response);

        mockMvc.perform(get("/v1/webhooks")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subscriptions").isArray());
    }

    // ========== Admin-on-behalf-of dual-auth (v0.1.25.16, spec v0.1.25.14) ==========

    @Test
    void listWebhooks_withAdminKey_andTenantQuery_returns200() throws Exception {
        WebhookListResponse response = WebhookListResponse.builder()
            .subscriptions(List.of()).hasMore(false).build();
        when(webhookService.listTenantVisible(eq("tenant-acme"), any(), any(), anyInt(), any())).thenReturn(response);

        mockMvc.perform(get("/v1/webhooks")
                        .header("X-Admin-API-Key", "test-admin-key")
                        .param("tenant", "tenant-acme"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subscriptions").isArray());

        verify(webhookService).listTenantVisible(eq("tenant-acme"), any(), any(), anyInt(), any());
    }

    @Test
    void listWebhooks_withAdminKey_missingTenantQuery_returns400() throws Exception {
        mockMvc.perform(get("/v1/webhooks")
                        .header("X-Admin-API-Key", "test-admin-key"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("tenant query parameter is required")));
    }

    @Test
    void listWebhooks_withApiKey_andTenantQuery_returns400() throws Exception {
        // Tenant-key callers MUST NOT set the tenant query param (would let
        // a tenant list a peer's subscriptions by tenant_id guessing).
        setupApiKeyAuth();

        mockMvc.perform(get("/v1/webhooks")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("tenant", "tenant-other"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("MUST NOT be set")));
    }

    @Test
    void getWebhook_withAdminKey_crossTenant_returns200() throws Exception {
        // Admin has no effective tenant — can read any subscription.
        WebhookSubscription sub = WebhookSubscription.builder()
            .subscriptionId("whsub_other").tenantId("tenant-other").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_other")).thenReturn(sub);

        mockMvc.perform(get("/v1/webhooks/whsub_other")
                        .header("X-Admin-API-Key", "test-admin-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.subscription_id").value("whsub_other"));
    }

    @Test
    void updateWebhook_withAdminKey_crossTenant_returns200_andAuditTaggedAdminOnBehalfOf() throws Exception {
        WebhookSubscription existing = WebhookSubscription.builder()
            .subscriptionId("whsub_x").tenantId("tenant-x").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.getForUpdate("whsub_x")).thenReturn(existing);
        WebhookSubscription updated = WebhookSubscription.builder()
            .subscriptionId("whsub_x").tenantId("tenant-x").url("https://example.com/wh")
            .status(WebhookStatus.PAUSED).createdAt(Instant.now()).build();
        when(webhookService.update(eq(existing), any())).thenReturn(updated);

        mockMvc.perform(patch("/v1/webhooks/whsub_x")
                        .header("X-Admin-API-Key", "test-admin-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PAUSED\"}"))
                .andExpect(status().isOk());

        // Audit subject is the owning tenant (resolved from the subscription),
        // NOT the admin caller (admin has no tenant). actor_type=admin_on_behalf_of
        // so security review can tell admin-driven pauses from tenant self-service.
        verify(auditRepository).log(argThat(entry ->
                "updateTenantWebhook".equals(entry.getOperation()) &&
                "tenant-x".equals(entry.getTenantId()) &&
                entry.getMetadata() != null &&
                "admin_on_behalf_of".equals(entry.getMetadata().get("actor_type"))));
    }

    @Test
    void deleteWebhook_withAdminKey_crossTenant_returns204_andAuditTaggedAdminOnBehalfOf() throws Exception {
        WebhookSubscription existing = WebhookSubscription.builder()
            .subscriptionId("whsub_x").tenantId("tenant-x").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_x")).thenReturn(existing);

        mockMvc.perform(delete("/v1/webhooks/whsub_x")
                        .header("X-Admin-API-Key", "test-admin-key"))
                .andExpect(status().isNoContent());

        verify(webhookService).delete("whsub_x");
        verify(auditRepository).log(argThat(entry ->
                "deleteTenantWebhook".equals(entry.getOperation()) &&
                "tenant-x".equals(entry.getTenantId()) &&
                entry.getMetadata() != null &&
                "admin_on_behalf_of".equals(entry.getMetadata().get("actor_type"))));
    }

    @Test
    void testWebhook_withAdminKey_crossTenant_returns200() throws Exception {
        WebhookSubscription existing = WebhookSubscription.builder()
            .subscriptionId("whsub_x").tenantId("tenant-x").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_x")).thenReturn(existing);
        when(webhookService.test("whsub_x")).thenReturn(
            WebhookTestResponse.builder().success(true).responseStatus(200).build());

        mockMvc.perform(post("/v1/webhooks/whsub_x/test")
                        .header("X-Admin-API-Key", "test-admin-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        verify(auditRepository).log(argThat(entry ->
                "testTenantWebhook".equals(entry.getOperation()) &&
                "tenant-x".equals(entry.getTenantId()) &&
                entry.getMetadata() != null &&
                "admin_on_behalf_of".equals(entry.getMetadata().get("actor_type"))));
    }

    @Test
    void listDeliveries_withAdminKey_crossTenant_returns200() throws Exception {
        WebhookSubscription existing = WebhookSubscription.builder()
            .subscriptionId("whsub_x").tenantId("tenant-x").url("https://example.com/wh")
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_x")).thenReturn(existing);
        WebhookDeliveryListResponse deliveries = WebhookDeliveryListResponse.builder()
            .deliveries(List.of()).hasMore(false).build();
        when(webhookService.listDeliveries(eq("whsub_x"), any(), any(), any(), any(), anyInt()))
            .thenReturn(deliveries);

        mockMvc.perform(get("/v1/webhooks/whsub_x/deliveries")
                        .header("X-Admin-API-Key", "test-admin-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveries").isArray());
    }

    @Test
    void createWebhook_withAdminKey_returns401() throws Exception {
        // createTenantWebhook is NOT in the dual-auth allowlist — admin
        // cannot mint subscriptions on a tenant's behalf. The interceptor
        // falls through to ApiKey validation (no tenant key present) and
        // returns 401. Provenance footgun guard.
        mockMvc.perform(post("/v1/webhooks")
                        .header("X-Admin-API-Key", "test-admin-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://example.com/wh\",\"event_types\":[\"budget.created\"]}"))
                .andExpect(status().isUnauthorized());
    }

    // ========== API key scope_filter (governance spec 0.1.25.50) ==========

    private static final String ENG = "tenant:tenant-1/workspace:eng/*";
    private static final String CREATE = "{\"url\":\"https://example.com/wh\",\"event_types\":[\"budget.created\"]%s}";

    private void setupFilteredKey() {
        when(apiKeyRepository.validate("filtered-key")).thenReturn(ApiKeyValidationResponse.builder()
            .valid(true).tenantId("tenant-1").keyId("key_2").scopeFilter(List.of("workspace:eng"))
            .permissions(List.of("webhooks:read", "webhooks:write")).build());
    }

    private WebhookSubscription stored(String tenantId, String scopeFilter) {
        WebhookSubscription sub = WebhookSubscription.builder().subscriptionId("whsub_1").tenantId(tenantId)
            .url("https://example.com/wh").eventTypes(List.of(EventType.BUDGET_CREATED)).scopeFilter(scopeFilter)
            .status(WebhookStatus.ACTIVE).createdAt(Instant.now()).build();
        when(webhookService.get("whsub_1")).thenReturn(sub);
        when(webhookService.getForUpdate("whsub_1")).thenReturn(sub);
        return sub;
    }

    private org.springframework.test.web.servlet.ResultActions asFilteredKey(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header("X-Cycles-API-Key", "filtered-key")
            .contentType(MediaType.APPLICATION_JSON));
    }

    private void verifyNothingChanged() {
        verify(webhookService, never()).create(any(), any());
        verify(webhookService, never()).update(any(WebhookSubscription.class), any());
        verify(webhookService, never()).delete(any());
        verify(webhookService, never()).test(any());
        verify(webhookService, never()).listDeliveries(any(), any(), any(), any(), any(), anyInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"scope_filter\":\"\"", ",\"scope_filter\":\"*\"",
        ",\"scope_filter\":\"tenant:tenant-1/*\"", ",\"scope_filter\":\"tenant:tenant-1/workspace:eng*\""})
    void createWebhook_filteredKey_widerSubscriptionIsForbidden(String scopeFilter) throws Exception {
        setupFilteredKey();

        asFilteredKey(post("/v1/webhooks").content(CREATE.formatted(scopeFilter)))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        verifyNothingChanged();
    }

    @Test
    void createWebhook_filteredKey_subscriptionWithinTheFilterIsCreated() throws Exception {
        setupFilteredKey();
        WebhookSubscription sub = stored("tenant-1", ENG);
        when(webhookService.create(eq("tenant-1"), argThat(r -> ENG.equals(r.getScopeFilter()))))
            .thenReturn(WebhookCreateResponse.builder().subscription(sub).signingSecret("whsec_abc").build());

        asFilteredKey(post("/v1/webhooks").content(CREATE.formatted(",\"scope_filter\":\"" + ENG + "\"")))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.subscription.scope_filter").value(ENG));
    }

    @Test
    void filteredKey_widerSubscriptionIsForbiddenOnEveryOperation() throws Exception {
        setupFilteredKey();
        for (String wider : new String[] {null, "tenant:tenant-1/*", "tenant:tenant-1/workspace:hr/*"}) {
            stored("tenant-1", wider);
            for (var request : List.of(get("/v1/webhooks/whsub_1"), delete("/v1/webhooks/whsub_1"),
                    post("/v1/webhooks/whsub_1/test"), get("/v1/webhooks/whsub_1/deliveries"),
                    patch("/v1/webhooks/whsub_1").content("{\"url\":\"https://other.example.com/wh\"}"),
                    patch("/v1/webhooks/whsub_1").content("{\"scope_filter\":\"" + ENG + "\"}"))) {
                asFilteredKey(request).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("FORBIDDEN"));
            }
        }
        verifyNothingChanged();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "*", "tenant:tenant-1/*"})
    void updateWebhook_filteredKey_cannotWidenItsSubscription(String scopeFilter) throws Exception {
        setupFilteredKey();
        stored("tenant-1", ENG);

        asFilteredKey(patch("/v1/webhooks/whsub_1").content("{\"scope_filter\":\"" + scopeFilter + "\"}"))
            .andExpect(status().isForbidden());

        verifyNothingChanged();
    }

    @Test
    void filteredKey_canUseASubscriptionWithinItsFilter() throws Exception {
        setupFilteredKey();
        WebhookSubscription sub = stored("tenant-1", ENG);
        when(webhookService.update(eq(sub), any())).thenReturn(sub);
        when(webhookService.test("whsub_1")).thenReturn(WebhookTestResponse.builder().success(true)
            .responseTimeMs(5).eventId("evt_1").build());
        when(webhookService.listDeliveries(eq("whsub_1"), any(), any(), any(), any(), anyInt()))
            .thenReturn(WebhookDeliveryListResponse.builder().deliveries(List.of()).hasMore(false).build());

        asFilteredKey(get("/v1/webhooks/whsub_1")).andExpect(status().isOk());
        asFilteredKey(patch("/v1/webhooks/whsub_1").content("{\"status\":\"PAUSED\"}")).andExpect(status().isOk());
        asFilteredKey(patch("/v1/webhooks/whsub_1")
            .content("{\"scope_filter\":\"tenant:tenant-1/workspace:eng/agent:a\"}")).andExpect(status().isOk());
        asFilteredKey(post("/v1/webhooks/whsub_1/test")).andExpect(status().isOk());
        asFilteredKey(get("/v1/webhooks/whsub_1/deliveries")).andExpect(status().isOk());
        asFilteredKey(delete("/v1/webhooks/whsub_1")).andExpect(status().isNoContent());
    }

    @Test
    void filteredKey_otherTenantsSubscriptionIsStill404() throws Exception {
        setupFilteredKey();
        stored("tenant-2", null);

        asFilteredKey(get("/v1/webhooks/whsub_1")).andExpect(status().isNotFound());
    }

    @Test
    void listWebhooks_passesTheKeysRestriction() throws Exception {
        setupApiKeyAuth();
        setupFilteredKey();
        ArgumentCaptor<Predicate<String>> allowed = ArgumentCaptor.captor();
        when(webhookService.listTenantVisible(eq("tenant-1"), any(), any(), anyInt(), allowed.capture()))
            .thenReturn(WebhookListResponse.builder().subscriptions(List.of()).hasMore(false).build());

        asFilteredKey(get("/v1/webhooks")).andExpect(status().isOk());
        assertThat(allowed.getValue()).accepts(ENG).rejects("tenant:tenant-1/*", null);

        mockMvc.perform(get("/v1/webhooks").header("X-Cycles-API-Key", "valid-api-key")).andExpect(status().isOk());
        assertThat(allowed.getValue()).accepts(ENG, "tenant:tenant-1/*", null);
    }
}
