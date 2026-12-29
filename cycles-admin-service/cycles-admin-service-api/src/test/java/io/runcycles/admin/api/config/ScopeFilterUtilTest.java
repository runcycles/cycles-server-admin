package io.runcycles.admin.api.config;

import io.runcycles.admin.data.exception.GovernanceException;
import io.runcycles.admin.data.repository.WebhookRepository;
import io.runcycles.admin.model.webhook.WebhookSubscription;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ScopeFilterUtil")
class ScopeFilterUtilTest {

    @Test
    void restrictedListPredicateRejectsAbsentScopesAndIgnoresEmptyFilterEntries() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", java.util.Arrays.asList(null, " ", "workspace:eng"));
        var allowed = ScopeFilterUtil.allowedScopes(request);
        assertThat(allowed.test(null)).isFalse();
        assertThat(allowed.test("tenant:t/workspace:eng")).isTrue();
        assertThat(allowed.test("tenant:t/workspace:sales")).isFalse();
    }

    @Test
    void bareStarEntryDoesNotAuthorizePolicyPatternEndingInStar() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("*"));
        assertThat(ScopeFilterUtil.allowedScopes(request).test("tenant:acme/*")).isFalse();
        assertThatThrownBy(() -> ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/*"))
            .isInstanceOf(GovernanceException.class);
    }

    @Test
    void deniedScopeIsNotNamedInTheError() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng"));
        assertThatThrownBy(() -> ScopeFilterUtil.enforceScopeFilter(request, "tenant:other/workspace:secret"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageNotContaining("other")
            .hasMessageNotContaining("secret");
    }

    // --- matchesScope ---

    @Test
    void matchesScope_bareStarNeverMatchesTerminalStarSegment() {
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/*", "*")).isFalse();
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/*", "tenant:acme")).isTrue();
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/agent:*", "agent:*")).isTrue();
    }

    @Test
    void matchesScope_exactSegmentMatch() {
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/workspace:eng", "workspace:eng")).isTrue();
    }

    @Test
    void matchesScope_noMatch() {
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/workspace:sales", "workspace:eng")).isFalse();
    }

    @Test
    void matchesScope_wildcardMatchesAnyValue() {
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/agent:bot1", "agent:*")).isTrue();
    }

    @Test
    void matchesScope_wildcardNoMatch() {
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/workspace:eng", "agent:*")).isFalse();
    }

    @Test
    void matchesScope_wildcardDoesNotMatchSubstring() {
        // "agent:*" must NOT match "reagent:bot" — segment-based, not substring
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/reagent:bot", "agent:*")).isFalse();
    }

    @Test
    void matchesScope_firstSegment() {
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme", "tenant:acme")).isTrue();
    }

    @Test
    void matchesScope_partialValueNoMatch() {
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/workspace:engineering", "workspace:eng")).isFalse();
    }

    @Test
    void matchesScope_bareAsteriskDoesNotMatchAll() {
        // Bare "*" is malformed — must be "key:*" format. Should not match.
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme/workspace:eng", "*")).isFalse();
    }

    @Test
    void matchesScope_colonAsteriskTooShort_noMatch() {
        // ":*" alone is malformed — prefix would be empty
        assertThat(ScopeFilterUtil.matchesScope("tenant:acme", ":*")).isFalse();
    }

    // --- enforceScopeFilter ---

    @Test
    void enforceScopeFilter_nullScopeFilter_allows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        // No scope_filter attribute set
        ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:eng");
        // Should not throw
    }

    @Test
    void enforceScopeFilter_emptyScopeFilter_allows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of());
        ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:eng");
        // Should not throw
    }

    @Test
    void enforceScopeFilter_nullScope_skips() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng"));
        ScopeFilterUtil.enforceScopeFilter(request, null);
        // Should not throw
    }

    @Test
    void enforceScopeFilter_blankScope_skips() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng"));
        ScopeFilterUtil.enforceScopeFilter(request, "");
        // Should not throw
    }

    @Test
    void enforceScopeFilter_matchingScope_allows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng"));
        ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:eng");
        // Should not throw
    }

    @Test
    void enforceScopeFilter_nonMatchingScope_throws403() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng"));

        assertThatThrownBy(() ->
                ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:sales"))
                .isInstanceOf(GovernanceException.class)
                .hasFieldOrPropertyWithValue("httpStatus", 403);
    }

    @Test
    void enforceScopeFilter_multipleFilters_anyMatch_allows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng", "workspace:sales"));
        ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:sales");
        // Should not throw — matches second filter
    }

    @Test
    void enforceScopeFilter_wildcardFilter_allows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("agent:*"));
        ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:eng/agent:bot1");
        // Should not throw — matches wildcard
    }

    @Test
    void enforceScopeFilter_nullFilterEntries_skippedGracefully() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        // Can't use List.of() with nulls, use Arrays.asList
        request.setAttribute("authenticated_scope_filter",
                java.util.Arrays.asList(null, "workspace:eng"));
        ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:eng");
        // Should not throw — null entry skipped, second entry matches
    }

    @Test
    void enforceScopeFilter_onlyNullFilterEntries_throws403() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter",
                java.util.Arrays.asList(null, null));

        assertThatThrownBy(() ->
                ScopeFilterUtil.enforceScopeFilter(request, "tenant:acme/workspace:eng"))
                .isInstanceOf(GovernanceException.class)
                .hasFieldOrPropertyWithValue("httpStatus", 403);
    }

    @Test
    void enforceBudgetScopeFilter_uppercaseEntryDoesNotAuthorizeUppercaseSubmission() {
        // Budgets are stored lowercase; spec compares entries with the canonical path.
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:ENG"));

        assertThatThrownBy(() ->
                ScopeFilterUtil.enforceBudgetScopeFilter(request, "tenant:acme/workspace:ENG"))
                .isInstanceOf(GovernanceException.class)
                .hasFieldOrPropertyWithValue("httpStatus", 403);
    }

    @Test
    void enforceBudgetScopeFilter_lowercaseEntryAuthorizesMixedCaseSubmission() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng"));
        ScopeFilterUtil.enforceBudgetScopeFilter(request, "Tenant:Acme/Workspace:ENG");
        // Should not throw: canonical path is tenant:acme/workspace:eng
    }

    @Test
    void enforceBudgetScopeFilter_matchesTheScopeStorageUses() {
        // Authorization must use the exact canonical form the ledger is stored under.
        String submitted = "tenant:acme/workspace:Infra";
        String stored = io.runcycles.admin.data.repository.BudgetRepository.canonicalScope(submitted);
        String storedSegment = stored.substring(stored.indexOf("workspace:"));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of(storedSegment));
        ScopeFilterUtil.enforceBudgetScopeFilter(request, submitted);
        // Should not throw
    }

    @Test
    void enforceBudgetScopeFilter_nullScope_skips() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", List.of("workspace:eng"));
        ScopeFilterUtil.enforceBudgetScopeFilter(request, null);
        // Should not throw: list queries without a scope param
    }

    // ---- Webhook subscription filters (governance spec 0.1.25.50) ----

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
        "tenant:acme/workspace:eng/*,       workspace:eng, true",
        "tenant:acme/workspace:eng,         workspace:eng, true",
        "tenant:acme/workspace:eng/agent:*, workspace:eng, true",
        "Tenant:Acme/Workspace:Eng/*,       workspace:eng, true",
        "tenant:acme/workspace:*,           workspace:*,   true",
        "tenant:acme/workspace:e*,          workspace:*,   true",
        "tenant:acme/*,                     tenant:acme,   true",
        "tenant:acme/workspace:eng*,        workspace:eng, false",
        "tenant:acme/workspace:e*,          workspace:eng, false",
        "tenant:acme/workspace*,            workspace:*,   false",
        "tenant:acme/*,                     workspace:eng, false",
        "tenant:acme/workspace:hr/*,        workspace:eng, false",
        "tenant:acme/workspace:eng/*,       workspace:ENG, false",
        "/*,                                workspace:eng, false",
        "*,                                 *,             false",
        "*,                                 tenant:acme,   false",
        "'',                                tenant:acme,   false",
        "null,                              tenant:acme,   false"})
    void subscriptionFilter_mustStayWithinTheKeysFilter(String subscriptionFilter, String entry, boolean allowed) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticated_scope_filter", java.util.Arrays.asList(null, "", entry));

        assertThat(ScopeFilterUtil.allowedSubscriptionFilters(request).test(subscriptionFilter)).isEqualTo(allowed);
        if (allowed) {
            ScopeFilterUtil.enforceSubscriptionScopeFilter(request, subscriptionFilter);
        } else {
            assertThatThrownBy(() -> ScopeFilterUtil.enforceSubscriptionScopeFilter(request, subscriptionFilter))
                .isInstanceOf(GovernanceException.class)
                .hasFieldOrPropertyWithValue("httpStatus", 403);
        }
    }

    @Test
    void subscriptionFilter_keyWithoutScopeFilterMayUseAnySubscription() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        ScopeFilterUtil.enforceSubscriptionScopeFilter(request, null);
        request.setAttribute("authenticated_scope_filter", List.of());
        ScopeFilterUtil.enforceSubscriptionScopeFilter(request, "*");
        // Should not throw
    }

    /** Compares the rule with the matcher that decides which events a subscription receives. */
    @Test
    void subscriptionFilter_allowedValueNeverMatchesAForbiddenScope() {
        List<String> scopes = new java.util.ArrayList<>(java.util.Arrays.asList(null, ""));
        for (String workspace : List.of("", "/workspace:eng", "/workspace:engineering", "/workspace:Eng", "/workspace:hr")) {
            for (String agent : List.of("", "/agent:a", "/agent:b")) scopes.add("tenant:acme" + workspace + agent);
        }
        java.util.Set<String> subscriptionFilters = new java.util.HashSet<>(java.util.Arrays.asList(null, "", " ", "*"));
        for (String scope : scopes) {
            if (scope == null) continue;
            for (int i = 0; i <= scope.length(); i++) subscriptionFilters.add(scope.substring(0, i) + "*");
            subscriptionFilters.add(scope);
            subscriptionFilters.add(scope + "/*");
        }
        List<String> entries = List.of("workspace:eng", "workspace:*", "workspace:e*", "workspace:Eng", "agent:a",
            "agent:*", "tenant:acme", "*", "");
        int allowed = 0;
        for (String first : entries) {
            for (String second : entries) {
                MockHttpServletRequest request = new MockHttpServletRequest();
                request.setAttribute("authenticated_scope_filter", List.of(first, second));
                var allowedScope = ScopeFilterUtil.allowedScopes(request);
                var allowedFilter = ScopeFilterUtil.allowedSubscriptionFilters(request);
                for (String subscriptionFilter : subscriptionFilters) {
                    if (!allowedFilter.test(subscriptionFilter)) continue;
                    allowed++;
                    var subscription = WebhookSubscription.builder().scopeFilter(subscriptionFilter).build();
                    assertThat(scopes)
                        .filteredOn(scope -> WebhookRepository.matchesScope(subscription, scope))
                        .as("key %s, %s; subscription %s", first, second, subscriptionFilter)
                        .allMatch(scope -> scope != null && allowedScope.test(scope.toLowerCase(java.util.Locale.ROOT)));
                }
            }
        }
        assertThat(allowed).isPositive();
    }
}
