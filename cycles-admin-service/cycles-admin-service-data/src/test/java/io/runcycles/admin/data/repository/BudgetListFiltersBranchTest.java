package io.runcycles.admin.data.repository;

import io.runcycles.admin.model.budget.BudgetLedger;
import io.runcycles.admin.model.budget.BudgetStatus;
import io.runcycles.admin.model.shared.Amount;
import io.runcycles.admin.model.shared.UnitEnum;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BudgetListFiltersBranchTest {

    @Test
    void credentialScopeAppliesEvenWithNoRequestedPrefix() {
        BudgetListFilters restricted = new BudgetListFilters(null, null, null, null, null, null,
            null, null, scope -> scope.endsWith("/workspace:east"));
        assertThat(restricted.matches(BudgetLedger.builder().scope("tenant:t/workspace:east").build())).isTrue();
        assertThat(restricted.matches(BudgetLedger.builder().scope("tenant:t/workspace:west").build())).isFalse();
    }

    @Test
    void nullableAmountsAndEachUtilizationBoundHaveDefinedSemantics() {
        BudgetLedger noAmounts = ledger("tenant-acme", "tenant:acme/workspace:eng", null, null, null);
        assertThat(new BudgetListFilters(null, null, null, null, false, null, null)
                .matches(noAmounts)).isTrue();
        assertThat(new BudgetListFilters(null, null, null, null, null, null, 0.0)
                .matches(noAmounts)).isTrue();

        BudgetLedger noSpent = ledger("tenant-acme", "tenant:acme/workspace:eng", 100L, null, 0L);
        assertThat(new BudgetListFilters(null, null, null, null, null, 0.0, 0.0)
                .matches(noSpent)).isTrue();
        assertThat(new BudgetListFilters(null, null, null, null, null, null, -0.1)
                .matches(noSpent)).isFalse();
    }

    @Test
    void searchChecksTenantThenScopeAndRejectsWhenNeitherMatches() {
        BudgetLedger ledger = ledger("tenant-acme", "tenant:acme/workspace:engineering", 100L, 50L, 0L);

        assertThat(new BudgetListFilters(null, null, null, null, null, null, null, "ACME")
                .matches(ledger)).isTrue();
        assertThat(new BudgetListFilters(null, null, null, null, null, null, null, "engineering")
                .matches(ledger)).isTrue();
        assertThat(new BudgetListFilters(null, null, null, null, null, null, null, "finance")
                .matches(ledger)).isFalse();
    }

    private static BudgetLedger ledger(String tenantId, String scope, Long allocated, Long spent, Long debt) {
        return BudgetLedger.builder()
                .ledgerId("ledger-1")
                .tenantId(tenantId)
                .scope(scope)
                .unit(UnitEnum.TOKENS)
                .allocated(allocated == null ? null : new Amount(UnitEnum.TOKENS, allocated))
                .spent(spent == null ? null : new Amount(UnitEnum.TOKENS, spent))
                .debt(debt == null ? null : new Amount(UnitEnum.TOKENS, debt))
                .isOverLimit(false)
                .status(BudgetStatus.ACTIVE)
                .build();
    }

    @org.junit.jupiter.api.Test
    void fromBulkFilter_usesCanonicalScopePrefix() {
        // listBudgets lowercases scope_prefix; the bulk path must select the same rows.
        io.runcycles.admin.model.budget.BudgetBulkFilter bulk = io.runcycles.admin.model.budget.BudgetBulkFilter.builder()
                .scopePrefix("Tenant:Acme/Workspace:ENG").build();
        BudgetListFilters filters = BudgetListFilters.fromBulkFilter(bulk);
        org.assertj.core.api.Assertions.assertThat(filters.scopePrefix()).isEqualTo("tenant:acme/workspace:eng");
    }

    @org.junit.jupiter.api.Test
    void fromBulkFilter_nullScopePrefixStaysNull() {
        BudgetListFilters filters = BudgetListFilters.fromBulkFilter(
                io.runcycles.admin.model.budget.BudgetBulkFilter.builder().build());
        org.assertj.core.api.Assertions.assertThat(filters.scopePrefix()).isNull();
    }

    @org.junit.jupiter.api.Test
    void scopePrefix_matchesSelfAndDescendantsButNotSiblings() {
        org.assertj.core.api.Assertions.assertThat(BudgetListFilters.matchesScopePrefix(
                "tenant:acme/workspace:eng", "tenant:acme/workspace:eng")).isTrue();
        org.assertj.core.api.Assertions.assertThat(BudgetListFilters.matchesScopePrefix(
                "tenant:acme/workspace:eng/agent:a", "tenant:acme/workspace:eng")).isTrue();
        // Sibling sharing a string prefix: a bulk RESET must not reach it.
        org.assertj.core.api.Assertions.assertThat(BudgetListFilters.matchesScopePrefix(
                "tenant:acme/workspace:engineering", "tenant:acme/workspace:eng")).isFalse();
        org.assertj.core.api.Assertions.assertThat(BudgetListFilters.matchesScopePrefix(
                "tenant:acme/workspace:eng/agent:a", "tenant:acme/workspace:eng/")).isTrue();
        org.assertj.core.api.Assertions.assertThat(BudgetListFilters.matchesScopePrefix(
                "tenant:acme/workspace:eng", "")).isTrue();
        org.assertj.core.api.Assertions.assertThat(BudgetListFilters.matchesScopePrefix(
                null, "tenant:acme")).isFalse();
    }

    @org.junit.jupiter.api.Test
    void bulkFilter_excludesSiblingScope() {
        BudgetListFilters filters = BudgetListFilters.fromBulkFilter(
                io.runcycles.admin.model.budget.BudgetBulkFilter.builder()
                        .scopePrefix("tenant:acme/workspace:ENG").build());
        BudgetLedger sibling = BudgetLedger.builder()
                .scope("tenant:acme/workspace:engineering").unit(UnitEnum.USD_MICROCENTS).build();
        BudgetLedger child = BudgetLedger.builder()
                .scope("tenant:acme/workspace:eng/agent:a").unit(UnitEnum.USD_MICROCENTS).build();
        org.assertj.core.api.Assertions.assertThat(filters.matches(sibling)).isFalse();
        org.assertj.core.api.Assertions.assertThat(filters.matches(child)).isTrue();
    }
}
