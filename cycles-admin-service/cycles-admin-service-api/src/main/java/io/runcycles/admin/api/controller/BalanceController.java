package io.runcycles.admin.api.controller;
import io.runcycles.admin.data.repository.BudgetRepository;
import io.runcycles.admin.model.budget.BalanceQueryResponse;
import io.runcycles.admin.model.budget.BudgetStatus;
import io.runcycles.admin.model.shared.UnitEnum;
import io.runcycles.admin.api.config.ScopeFilterUtil;
import io.runcycles.admin.api.filter.RequestIdFilter;
import io.runcycles.admin.api.filter.TraceContextFilter;
import io.runcycles.admin.api.support.PageSlice;
import static io.runcycles.admin.api.logging.LogSanitizer.safe;
import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/v1/balances") @Tag(name = "Balances") @Validated
public class BalanceController {
    private static final Logger LOG = LoggerFactory.getLogger(BalanceController.class);
    @Autowired private BudgetRepository repository;
    @GetMapping @Operation(operationId = "getBalances", summary = "Query budget balances")
    public ResponseEntity<BalanceQueryResponse> query(
            @RequestParam(required = false) String tenant_id,
            @RequestParam(required = false) String scope_prefix,
            @RequestParam(required = false) UnitEnum unit,
            @RequestParam(defaultValue = "50") @Min(1) @Max(100) int limit,
            @RequestParam(required = false) String cursor,
            HttpServletRequest httpRequest) {
        // Enforce tenant scoping: always use authenticated tenant, ignore user-supplied tenant_id
        // Ledgers are stored under the canonical lowercase scope: authorize and
        // select rows with the same canonical prefix.
        String canonicalPrefix = io.runcycles.admin.data.repository.BudgetRepository.canonicalScope(scope_prefix);
        ScopeFilterUtil.enforceBudgetScopeFilter(httpRequest, canonicalPrefix);
        String effectiveTenantId = (String) httpRequest.getAttribute("authenticated_tenant_id");
        LOG.info("Balance query received: tenant_id={} requested_tenant_id_present={} scope_prefix={} unit={} limit={} cursor_present={} key_id={} request_id={} trace_id={}",
            safe(effectiveTenantId), tenant_id != null && !tenant_id.isBlank(), safe(scope_prefix), unit, limit,
            cursor != null && !cursor.isBlank(),
            safe(attr(httpRequest, "authenticated_key_id")),
            attr(httpRequest, RequestIdFilter.REQUEST_ID_ATTRIBUTE),
            attr(httpRequest, TraceContextFilter.TRACE_ID_ATTRIBUTE));
        int effectiveLimit = Math.max(1, Math.min(limit, 100));
        var page = PageSlice.from(
            repository.list(effectiveTenantId, new io.runcycles.admin.data.repository.BudgetListFilters(
                canonicalPrefix, unit, BudgetStatus.ACTIVE, null, null, null, null, null,
                ScopeFilterUtil.allowedScopes(httpRequest)), cursor, effectiveLimit + 1),
            effectiveLimit);
        var ledgers = page.items();
        boolean hasMore = page.hasMore();
        String nextCursor = hasMore ? ledgers.get(ledgers.size() - 1).getLedgerId() : null;
        BalanceQueryResponse response = BalanceQueryResponse.builder()
            .balances(ledgers)
            .hasMore(hasMore)
            .nextCursor(nextCursor)
            .build();
        return ResponseEntity.ok(response);
    }

    private static String attr(HttpServletRequest request, String name) {
        Object v = request.getAttribute(name);
        return safe(v);
    }
}
