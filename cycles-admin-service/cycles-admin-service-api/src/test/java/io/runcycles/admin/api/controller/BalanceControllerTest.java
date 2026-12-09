package io.runcycles.admin.api.controller;

import io.runcycles.admin.data.repository.ApiKeyRepository;
import io.runcycles.admin.data.repository.BudgetRepository;
import io.runcycles.admin.model.auth.ApiKeyValidationResponse;
import io.runcycles.admin.model.budget.*;
import io.runcycles.admin.model.shared.Amount;
import io.runcycles.admin.model.shared.UnitEnum;
import org.junit.jupiter.api.Test;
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

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(BalanceController.class)
@Import({MetricsTestConfiguration.class, ContractValidationConfig.class})
class BalanceControllerTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private BudgetRepository budgetRepository;
    @MockitoBean private ApiKeyRepository apiKeyRepository;
    @MockitoBean private JedisPool jedisPool;

    private void setupApiKeyAuth() {
        when(apiKeyRepository.validate("valid-api-key")).thenReturn(
                ApiKeyValidationResponse.builder()
                        .valid(true).tenantId("tenant-1").keyId("key_1")
                        .permissions(List.of("balances:read")).build());
    }

    @Test
    void queryBalances_returns200() throws Exception {
        setupApiKeyAuth();
        BudgetLedger ledger = BudgetLedger.builder()
                .ledgerId("led-1").scope("org/team1").unit(UnitEnum.USD_MICROCENTS)
                .allocated(new Amount(UnitEnum.USD_MICROCENTS, 1000L))
                .remaining(new Amount(UnitEnum.USD_MICROCENTS, 800L))
                .status(BudgetStatus.ACTIVE).createdAt(Instant.now()).build();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(51)))
                .thenReturn(List.of(ledger));

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balances").isArray())
                .andExpect(jsonPath("$.balances[0].ledger_id").value("led-1"));
    }

    @Test
    void queryBalances_emptyResult_returnsEmptyList() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(51)))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balances").isEmpty())
                .andExpect(jsonPath("$.has_more").value(false));
    }

    @Test
    void queryBalances_noApiKey_returns401() throws Exception {
        mockMvc.perform(get("/v1/balances"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void queryBalances_usesScopePrefixFilter() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> "org/".equals(f.scopePrefix()) && f.status() == BudgetStatus.ACTIVE), isNull(), eq(51)))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("scope_prefix", "org/"))
                .andExpect(status().isOk());

        verify(budgetRepository).list(eq("tenant-1"), argThat(f -> "org/".equals(f.scopePrefix()) && f.status() == BudgetStatus.ACTIVE), isNull(), eq(51));
    }

    @Test
    void queryBalances_mixedCasePrefix_selectsStoredLowercaseLedger() throws Exception {
        when(apiKeyRepository.validate("restricted-key")).thenReturn(
                ApiKeyValidationResponse.builder()
                        .valid(true).tenantId("tenant-1").keyId("key_1")
                        .permissions(List.of("balances:read"))
                        .scopeFilter(List.of("workspace:eng"))
                        .build());
        BudgetLedger stored = BudgetLedger.builder()
                .ledgerId("led-1").scope("tenant:acme/workspace:eng").unit(UnitEnum.USD_MICROCENTS)
                .status(BudgetStatus.ACTIVE).build();
        when(budgetRepository.list(eq("tenant-1"), any(), isNull(), eq(51))).thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "restricted-key")
                        .param("scope_prefix", "Tenant:Acme/Workspace:ENG"))
                .andExpect(status().isOk());

        verify(budgetRepository).list(eq("tenant-1"), argThat(f ->
                "tenant:acme/workspace:eng".equals(f.scopePrefix()) && f.matches(stored)), isNull(), eq(51));
    }

    @Test
    void queryBalances_usesAuthenticatedTenantId_ignoresUserSupplied() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(51)))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("tenant_id", "attacker-tenant"))
                .andExpect(status().isOk());

        verify(budgetRepository).list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(51));
    }

    @Test
    void queryBalances_emptyResult_nextCursorIsNull() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(51)))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.has_more").value(false))
                .andExpect(jsonPath("$.next_cursor").doesNotExist());
    }

    @Test
    void queryBalances_withUnitFilter_passesUnitToRepository() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.unit() == UnitEnum.TOKENS && f.status() == BudgetStatus.ACTIVE), isNull(), eq(51)))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("unit", "TOKENS"))
                .andExpect(status().isOk());

        verify(budgetRepository).list(eq("tenant-1"), argThat(f -> f.unit() == UnitEnum.TOKENS && f.status() == BudgetStatus.ACTIVE), isNull(), eq(51));
    }

    @Test
    void queryBalances_withCursorParam_passesToRepository() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), eq("led-abc"), eq(51)))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("cursor", "led-abc"))
                .andExpect(status().isOk());

        verify(budgetRepository).list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), eq("led-abc"), eq(51));
    }

    @Test
    void queryBalances_withCustomLimit_passesToRepository() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(11)))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("limit", "10"))
                .andExpect(status().isOk());

        verify(budgetRepository).list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(11));
    }

    @Test
    void queryBalances_hasMoreTrue_returnsNextCursor() throws Exception {
        setupApiKeyAuth();
        // Return one look-ahead row beyond the requested limit.
        BudgetLedger ledger = BudgetLedger.builder()
                .ledgerId("led-last").scope("org/team1").unit(UnitEnum.USD_MICROCENTS)
                .allocated(new Amount(UnitEnum.USD_MICROCENTS, 1000L))
                .remaining(new Amount(UnitEnum.USD_MICROCENTS, 800L))
                .status(BudgetStatus.ACTIVE).createdAt(Instant.now()).build();
        BudgetLedger lookahead = BudgetLedger.builder()
                .ledgerId("led-extra").scope("org/team2").unit(UnitEnum.USD_MICROCENTS)
                .allocated(new Amount(UnitEnum.USD_MICROCENTS, 1000L))
                .remaining(new Amount(UnitEnum.USD_MICROCENTS, 800L))
                .status(BudgetStatus.ACTIVE).createdAt(Instant.now()).build();
        when(budgetRepository.list(eq("tenant-1"), argThat(f -> f.status() == BudgetStatus.ACTIVE), isNull(), eq(2)))
                .thenReturn(List.of(ledger, lookahead));

        mockMvc.perform(get("/v1/balances")
                        .header("X-Cycles-API-Key", "valid-api-key")
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.has_more").value(true))
                .andExpect(jsonPath("$.next_cursor").value("led-last"));
    }

    @Test
    void queryBalancesBlankRequestedTenantAndCursorRemainAbsentDiagnostics() throws Exception {
        setupApiKeyAuth();
        when(budgetRepository.list(eq("tenant-1"), any(), any(), anyInt()))
            .thenReturn(List.of());

        mockMvc.perform(get("/v1/balances").header("X-Cycles-API-Key", "valid-api-key")
                .param("tenant_id", " ").param("cursor", " "))
            .andExpect(status().isOk());
    }
}
