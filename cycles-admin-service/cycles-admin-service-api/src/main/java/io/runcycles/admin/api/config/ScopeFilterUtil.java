package io.runcycles.admin.api.config;

import io.runcycles.admin.data.exception.GovernanceException;
import jakarta.servlet.http.HttpServletRequest;

import java.util.List;

/**
 * Enforces API key scope_filter restrictions per the governance spec.
 * A scope_filter entry restricts the key to scopes containing a matching segment.
 * Example: scope_filter=["workspace:eng"] allows "tenant:acme/workspace:eng" but not "tenant:acme/workspace:sales".
 * Wildcard: "agent:*" matches any scope containing an "agent:" segment.
 */
public final class ScopeFilterUtil {

    private ScopeFilterUtil() {}

    /**
     * Validates that the given scope is permitted by the API key's scope_filter.
     * If scope_filter is null or empty, all scopes are allowed (no restriction).
     * If the scope is null or blank, the check is skipped (list queries with no scope param).
     *
     * @throws GovernanceException with FORBIDDEN if scope does not match any filter entry
     */
    public static void enforceScopeFilter(HttpServletRequest request, String scope) {
        if (scope == null || scope.isBlank()) {
            return;
        }
        if (!allowedScopes(request).test(scope)) throw GovernanceException.scopeFilterDenied();
    }

    /**
     * Validates a budget scope (or budget scope prefix) against the API key's
     * scope_filter. Budget ledgers are stored under the lowercase canonical path,
     * and the governance and runtime specs compare scope_filter entries
     * case-sensitively with that canonical path. The submitted scope is therefore
     * lowercased with the same rule storage uses before matching, so an uppercase entry never authorizes a budget
     * whose stored scope it would not match, and admin agrees with the runtime.
     *
     * @throws GovernanceException with FORBIDDEN if scope does not match any filter entry
     */
    public static void enforceBudgetScopeFilter(HttpServletRequest request, String scope) {
        enforceScopeFilter(request, io.runcycles.admin.data.repository.BudgetRepository.canonicalScope(scope));
    }

    public static java.util.function.Predicate<String> allowedScopes(HttpServletRequest request) {
        List<String> filters = scopeFilter(request);
        return scope -> filters.isEmpty() || (scope != null && matchesAny(scope, filters));
    }

    /**
     * Rejects a webhook subscription that could receive events outside the API key's scope_filter.
     *
     * @param subscriptionFilter the subscription's own scope_filter, null when it has none
     * @throws GovernanceException with FORBIDDEN if the subscription is not permitted
     */
    public static void enforceSubscriptionScopeFilter(HttpServletRequest request, String subscriptionFilter) {
        if (!allowedSubscriptionFilters(request).test(subscriptionFilter)) {
            throw GovernanceException.scopeFilterDenied();
        }
    }

    /**
     * Webhook subscription scope_filter values that the API key may create or use (governance
     * spec 0.1.25.50, createTenantWebhook SCOPE FILTER). A value is allowed only when every
     * scope that {@code WebhookRepository.matchesScope} can match with it is allowed for the key.
     */
    public static java.util.function.Predicate<String> allowedSubscriptionFilters(HttpServletRequest request) {
        List<String> filters = scopeFilter(request);
        return value -> filters.isEmpty() || isSubscriptionAllowed(value, filters);
    }

    private static boolean isSubscriptionAllowed(String subscriptionFilter, List<String> filters) {
        // Without a filter, a subscription receives every event of the tenant.
        if (subscriptionFilter == null || subscriptionFilter.isBlank()) return false;
        String value = subscriptionFilter.toLowerCase(java.util.Locale.ROOT);
        if (!value.endsWith("*")) return matchesAny(value, filters);
        // A trailing "*" is a string prefix: only segments that end in "/" are fixed.
        // "workspace:eng*" also matches workspace:engineering.
        String prefix = value.substring(0, value.length() - 1);
        int lastSlash = prefix.lastIndexOf('/');
        if (lastSlash > 0 && matchesAny(prefix.substring(0, lastSlash), filters)) return true;
        // "kind:*" allows any value, so an unfinished last segment that names the kind is enough.
        String unfinished = prefix.substring(lastSlash + 1);
        return matchesAny(unfinished, filters.stream().filter(f -> f != null && f.endsWith(":*")).toList());
    }

    @SuppressWarnings("unchecked")
    private static List<String> scopeFilter(HttpServletRequest request) {
        Object attr = request.getAttribute("authenticated_scope_filter");
        return attr == null ? List.of() : (List<String>) attr;
    }

    private static boolean matchesAny(String scope, List<String> filters) {
        return filters.stream()
            .filter(filter -> filter != null && !filter.isBlank())
            .anyMatch(filter -> matchesScope(scope, filter));
    }

    /**
     * Checks if a scope path matches a filter entry using segment-based matching.
     * Scope paths look like "tenant:acme/workspace:eng/agent:bot1".
     * Filter "workspace:eng" matches if the scope contains that exact segment.
     * Filter "agent:*" matches if the scope contains any segment starting with "agent:".
     * A bare "*" filter matches nothing.
     */
    static boolean matchesScope(String scopePath, String filter) {
        // Governance spec 0.1.25.46: a bare "*" matches nothing. Without this check it
        // would equal the terminal "*" segment of a policy pattern such as "tenant:acme/*".
        if ("*".equals(filter)) return false;
        String[] segments = scopePath.split("/");
        // Wildcard filters must be "key:*" format (e.g. "agent:*"), not bare "*"
        if (filter.endsWith(":*") && filter.length() > 2) {
            // Wildcard: "agent:*" matches any segment starting with "agent:"
            String prefix = filter.substring(0, filter.length() - 1); // "agent:"
            for (String segment : segments) {
                if (segment.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
        // Exact segment match
        for (String segment : segments) {
            if (segment.equals(filter)) {
                return true;
            }
        }
        return false;
    }
}
