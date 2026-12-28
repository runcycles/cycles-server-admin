package io.runcycles.admin.api.controller;

import io.runcycles.admin.api.service.EventService;
import io.runcycles.admin.data.repository.AuditRepository;
import io.runcycles.admin.data.repository.ApiKeyRepository;
import io.runcycles.admin.model.auth.ApiKeyValidationResponse;
import io.runcycles.admin.model.event.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import io.runcycles.admin.api.support.MetricsTestConfiguration;
import io.runcycles.admin.api.contract.ContractValidationConfig;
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

@WebMvcTest(EventTenantController.class)
@Import({MetricsTestConfiguration.class, ContractValidationConfig.class})
class EventTenantControllerTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private EventService eventService;
    @MockitoBean private AuditRepository auditRepository;
    @MockitoBean private ApiKeyRepository apiKeyRepository;
    @MockitoBean private JedisPool jedisPool;

    private void setupApiKeyAuth() {
        setupApiKeyAuth(null);
    }

    private void setupApiKeyAuth(List<String> scopeFilter) {
        when(apiKeyRepository.validate("valid-api-key")).thenReturn(
                ApiKeyValidationResponse.builder()
                        .valid(true).tenantId("tenant-1").keyId("key_1").scopeFilter(scopeFilter)
                        .permissions(List.of("events:read")).build());
    }

    @Test
    void listEvents_autoScopedToTenant_returns200() throws Exception {
        setupApiKeyAuth();
        EventListResponse response = EventListResponse.builder()
            .events(List.of()).hasMore(false).build();
        when(eventService.listTenantVisible(eq("tenant-1"), any(), any(), any(), any(), any(), any(), any(), anyInt(), any()))
            .thenReturn(response);

        mockMvc.perform(get("/v1/events")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events").isArray());

        verify(eventService).listTenantVisible(eq("tenant-1"), any(), any(), any(), any(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void listEvents_noApiKey_returns401() throws Exception {
        mockMvc.perform(get("/v1/events"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void listEvents_withFilters_passes() throws Exception {
        setupApiKeyAuth();
        EventListResponse response = EventListResponse.builder()
            .events(List.of()).hasMore(false).build();
        when(eventService.listTenantVisible(eq("tenant-1"), eq("budget.created"), eq("budget"), any(), any(), any(), any(), any(), anyInt(), any()))
            .thenReturn(response);

        mockMvc.perform(get("/v1/events")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("event_type", "budget.created")
                        .param("category", "budget"))
                .andExpect(status().isOk());

        verify(eventService).listTenantVisible(eq("tenant-1"), eq("budget.created"), eq("budget"), any(), any(), any(), any(), any(), anyInt(), any());
    }

    @Test
    void listEvents_filteredKey_passesItsScopeFilterAndNeverChecksTheScopeParameter() throws Exception {
        setupApiKeyAuth(List.of("workspace:eng", "agent:*"));

        Predicate<String> allowed = allowedScopesFor("tenant:tenant-1");

        assertThat(allowed).accepts("tenant:tenant-1/workspace:eng", "tenant:tenant-1/workspace:hr/agent:bot");
        assertThat(allowed).rejects("tenant:tenant-1", "tenant:tenant-1/workspace:engineering", "", " ", null);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void listEvents_unfilteredKey_seesEveryScope(List<String> scopeFilter) throws Exception {
        setupApiKeyAuth(scopeFilter);

        assertThat(allowedScopesFor("tenant:tenant-1")).accepts("tenant:tenant-1/workspace:hr", "", null);
    }

    /** Runs the query with the given scope parameter and returns the restriction the service received. */
    @SuppressWarnings("unchecked")
    private Predicate<String> allowedScopesFor(String scope) throws Exception {
        ArgumentCaptor<Predicate<String>> allowed = ArgumentCaptor.forClass(Predicate.class);
        when(eventService.listTenantVisible(eq("tenant-1"), any(), any(), eq(scope), any(), any(), any(), any(),
            anyInt(), allowed.capture())).thenReturn(EventListResponse.builder().events(List.of()).hasMore(false).build());

        mockMvc.perform(get("/v1/events").header("X-Cycles-API-Key", "valid-api-key").param("scope", scope))
                .andExpect(status().isOk());
        return allowed.getValue();
    }

    @Test
    void listEvents_clampsLimitTo100() throws Exception {
        setupApiKeyAuth();
        EventListResponse response = EventListResponse.builder()
            .events(List.of()).hasMore(false).build();
        when(eventService.listTenantVisible(eq("tenant-1"), any(), any(), any(), any(), any(), any(), any(), eq(100), any()))
            .thenReturn(response);

        mockMvc.perform(get("/v1/events")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("limit", "999"))
                .andExpect(status().isOk());

        verify(eventService).listTenantVisible(eq("tenant-1"), any(), any(), any(), any(), any(), any(), any(), eq(100), any());
    }

    @Test
    void listEvents_adminOnlyEventType_returns400() throws Exception {
        setupApiKeyAuth();

        mockMvc.perform(get("/v1/events")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("event_type", "api_key.created"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    }

    @Test
    void listEvents_adminOnlyCategory_returns400() throws Exception {
        setupApiKeyAuth();

        mockMvc.perform(get("/v1/events")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("category", "system"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    }

    @Test
    void listEvents_unknownEventType_returns400() throws Exception {
        setupApiKeyAuth();

        mockMvc.perform(get("/v1/events")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("event_type", "fake.nonexistent"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    }
}
