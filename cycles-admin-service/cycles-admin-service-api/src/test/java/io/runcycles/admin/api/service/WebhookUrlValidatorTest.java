package io.runcycles.admin.api.service;

import io.runcycles.admin.data.exception.GovernanceException;
import io.runcycles.admin.data.repository.WebhookSecurityConfigRepository;
import io.runcycles.admin.model.webhook.WebhookSecurityConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WebhookUrlValidatorTest {

    @Mock private WebhookSecurityConfigRepository configRepository;
    @InjectMocks private WebhookUrlValidator urlValidator;

    /**
     * Config with blocked CIDRs — used for tests that check private IP blocking.
     * Only use with IP-literal URLs to avoid DNS resolution in test environments.
     */
    private WebhookSecurityConfig configWithBlockedCidrs() {
        return WebhookSecurityConfig.builder()
            .allowHttp(false)
            .blockedCidrRanges(List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "127.0.0.0/8"))
            .build();
    }

    /**
     * Config without blocked CIDRs — avoids DNS resolution, suitable for scheme/pattern tests.
     */
    private WebhookSecurityConfig configNoCidrBlock(boolean allowHttp) {
        return WebhookSecurityConfig.builder()
            .allowHttp(allowHttp)
            .blockedCidrRanges(List.of())
            .build();
    }

    @Test
    void validate_nullUrl_throws() {
        assertThatThrownBy(() -> urlValidator.validate(null))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("URL is required");
    }

    @Test
    void validate_blankUrl_throws() {
        assertThatThrownBy(() -> urlValidator.validate("  "))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("URL is required");
    }

    @Test
    void validate_malformedUrl_throws() {
        // Use lenient since the stub may or may not be reached depending on parse failure path
        lenient().when(configRepository.get()).thenReturn(configNoCidrBlock(false));

        assertThatThrownBy(() -> urlValidator.validate("not a url at all ://"))
            .isInstanceOf(GovernanceException.class);
    }

    @Test
    void validate_noHost_throws() {
        when(configRepository.get()).thenReturn(configNoCidrBlock(true));

        assertThatThrownBy(() -> urlValidator.validate("http:///webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("No host in URL");
    }

    @Test
    void validate_unresolvableHost_throws() {
        WebhookSecurityConfig config = WebhookSecurityConfig.builder()
            .allowHttp(false)
            .blockedCidrRanges(List.of("10.0.0.0/8"))
            .build();
        when(configRepository.get()).thenReturn(config);

        assertThatThrownBy(() -> urlValidator.validate("https://host.invalid.test.nonexistent/webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("Cannot resolve hostname");
    }

    @Test
    void validate_httpUrlWithAllowHttpFalse_throws() {
        when(configRepository.get()).thenReturn(configNoCidrBlock(false));

        assertThatThrownBy(() -> urlValidator.validate("http://example.com/webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("HTTPS required");
    }

    @Test
    void validate_httpUrlWithAllowHttpTrue_passes() {
        when(configRepository.get()).thenReturn(configNoCidrBlock(true));

        // Should not throw — no CIDR blocking, no allowed patterns, HTTP permitted
        urlValidator.validate("http://example.com/webhook");
    }

    @Test
    void validate_httpsUrl_passes() {
        when(configRepository.get()).thenReturn(configNoCidrBlock(false));

        // Should not throw — no CIDR blocking, no allowed patterns
        urlValidator.validate("https://example.com/webhook");
    }

    @Test
    void validate_privateIp_localhost_throws() {
        when(configRepository.get()).thenReturn(configWithBlockedCidrs());

        assertThatThrownBy(() -> urlValidator.validate("https://127.0.0.1/webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("blocked IP");
    }

    @Test
    void validate_urlNotMatchingAllowedPatterns_throws() {
        WebhookSecurityConfig config = WebhookSecurityConfig.builder()
            .allowHttp(false)
            .blockedCidrRanges(List.of())
            .allowedUrlPatterns(List.of("https://allowed.com/*"))
            .build();
        when(configRepository.get()).thenReturn(config);

        assertThatThrownBy(() -> urlValidator.validate("https://other.com/webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("does not match any allowed pattern");
    }

    @Test
    void validate_urlMatchingAllowedPattern_passes() {
        WebhookSecurityConfig config = WebhookSecurityConfig.builder()
            .allowHttp(false)
            .blockedCidrRanges(List.of())
            .allowedUrlPatterns(List.of("https://allowed.com/*"))
            .build();
        when(configRepository.get()).thenReturn(config);

        // Should not throw
        urlValidator.validate("https://allowed.com/webhook");
    }

    @Test
    void validate_noAllowedPatterns_doesNotFilter() {
        when(configRepository.get()).thenReturn(configNoCidrBlock(false));

        // Should not throw — no patterns means allow all (use example.com — IANA reserved, always resolves)
        urlValidator.validate("https://example.com/webhook");
    }

    @Test
    void matchesGlob_wildcardMatchesAnyPath() {
        assertThat(urlValidator.matchesGlob("https://example.com/webhook/path", "https://example.com/*")).isTrue();
    }

    @Test
    void matchesGlob_exactMatch() {
        assertThat(urlValidator.matchesGlob("https://example.com/webhook", "https://example.com/webhook")).isTrue();
    }

    @Test
    void matchesGlob_noMatch() {
        assertThat(urlValidator.matchesGlob("https://other.com/webhook", "https://example.com/*")).isFalse();
    }

    @Test
    void matchesGlob_dotEscapedProperly() {
        // "example.com" in pattern should not match "exampleXcom"
        assertThat(urlValidator.matchesGlob("https://exampleXcom/webhook", "https://example.com/*")).isFalse();
    }

    @Test
    void validate_privateIp_allowedWhenCidrRangesEmpty() {
        // When blocked_cidr_ranges is empty, no IP-based blocking occurs
        when(configRepository.get()).thenReturn(configNoCidrBlock(true));

        // Should not throw — CIDR ranges are empty, HTTP is allowed
        urlValidator.validate("http://127.0.0.1/webhook");
    }

    @Test
    void validate_privateIp_blockedWhenCidrRangesConfigured() {
        WebhookSecurityConfig config = WebhookSecurityConfig.builder()
            .allowHttp(true)
            .blockedCidrRanges(List.of("127.0.0.0/8"))
            .build();
        when(configRepository.get()).thenReturn(config);

        assertThatThrownBy(() -> urlValidator.validate("http://127.0.0.1/webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("blocked IP");
    }

    @Test
    void validate_privateIp_allowedWhenSpecificRangeRemoved() {
        // Removing 127.0.0.0/8 from blocked ranges allows loopback
        WebhookSecurityConfig config = WebhookSecurityConfig.builder()
            .allowHttp(true)
            .blockedCidrRanges(List.of("10.0.0.0/8", "192.168.0.0/16"))
            .build();
        when(configRepository.get()).thenReturn(config);

        // Should not throw — 127.0.0.0/8 is not in the blocked ranges
        urlValidator.validate("http://127.0.0.1/webhook");
    }

    @Test
    void validate_siteLocalIp_blockedByCidr() {
        WebhookSecurityConfig config = WebhookSecurityConfig.builder()
            .allowHttp(true)
            .blockedCidrRanges(List.of("192.168.0.0/16"))
            .build();
        when(configRepository.get()).thenReturn(config);

        assertThatThrownBy(() -> urlValidator.validate("http://192.168.1.100/webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("blocked IP");
    }

    // --- CidrRange unit tests ---

    @Test
    void cidrRange_parse_validIpv4() {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("10.0.0.0/8");
        assertThat(range).isNotNull();
    }

    @Test
    void cidrRange_parse_invalidCidr_returnsNull() {
        assertThat(WebhookUrlValidator.CidrRange.parse("not-a-cidr")).isNull();
    }

    @Test
    void cidrRange_contains_matchingIp() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("10.0.0.0/8");
        assertThat(range.contains(InetAddress.getByName("10.255.0.1"))).isTrue();
    }

    @Test
    void cidrRange_contains_nonMatchingIp() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("10.0.0.0/8");
        assertThat(range.contains(InetAddress.getByName("11.0.0.1"))).isFalse();
    }

    @Test
    void cidrRange_contains_exactBoundary() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("192.168.1.0/24");
        assertThat(range.contains(InetAddress.getByName("192.168.1.255"))).isTrue();
        assertThat(range.contains(InetAddress.getByName("192.168.2.0"))).isFalse();
    }

    @Test
    void cidrRange_contains_nonAlignedPrefix() throws Exception {
        // /12 = 1.5 bytes — exercises the remaining-bits mask logic
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("172.16.0.0/12");
        assertThat(range.contains(InetAddress.getByName("172.16.0.1"))).isTrue();
        assertThat(range.contains(InetAddress.getByName("172.31.255.255"))).isTrue();
        assertThat(range.contains(InetAddress.getByName("172.32.0.0"))).isFalse();
    }

    @Test
    void cidrRange_ipv4v6_mismatch_returnsFalse() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("10.0.0.0/8");
        assertThat(range.contains(InetAddress.getByName("::1"))).isFalse();
    }

    @Test
    void cidrRange_ipv6_loopback() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("::1/128");
        assertThat(range.contains(InetAddress.getByName("::1"))).isTrue();
        assertThat(range.contains(InetAddress.getByName("::2"))).isFalse();
    }

    @Test
    void cidrRange_parse_invalidPrefixLength_returnsNull() {
        assertThat(WebhookUrlValidator.CidrRange.parse("10.0.0.0/33")).isNull();
        assertThat(WebhookUrlValidator.CidrRange.parse("10.0.0.0/-1")).isNull();
        assertThat(WebhookUrlValidator.CidrRange.parse("::1/129")).isNull();
    }

    @Test
    void cidrRange_parse_bareIp_defaultsToHostRoute() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("10.0.0.1");
        assertThat(range).isNotNull();
        assertThat(range.contains(InetAddress.getByName("10.0.0.1"))).isTrue();
        assertThat(range.contains(InetAddress.getByName("10.0.0.2"))).isFalse();
    }

    @Test
    void cidrRange_prefixZero_matchesAll() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("0.0.0.0/0");
        assertThat(range.contains(InetAddress.getByName("1.2.3.4"))).isTrue();
        assertThat(range.contains(InetAddress.getByName("255.255.255.255"))).isTrue();
    }

    @Test
    void cidrRange_ipv4MappedIpv6_resolvedAsIpv4() throws Exception {
        // Java's InetAddress.getByName("::ffff:x.x.x.x") returns Inet4Address,
        // so IPv4-mapped IPv6 addresses are naturally matched against IPv4 CIDR ranges
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("127.0.0.0/8");
        InetAddress mapped = InetAddress.getByName("::ffff:127.0.0.1");
        assertThat(mapped.getAddress().length).isEqualTo(4); // JVM resolves to IPv4
        assertThat(range.contains(mapped)).isTrue();
    }

    @Test
    void cidrRange_ipv4MappedIpv6_nonMatchingRange() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("10.0.0.0/8");
        InetAddress mapped = InetAddress.getByName("::ffff:127.0.0.1");
        assertThat(range.contains(mapped)).isFalse();
    }

    @Test
    void cidrRange_nullCidrInList_skipped() {
        // Null elements in the CIDR list should be silently skipped
        WebhookSecurityConfig config = WebhookSecurityConfig.builder()
            .allowHttp(true)
            .blockedCidrRanges(Arrays.asList("127.0.0.0/8", null, "10.0.0.0/8"))
            .build();
        when(configRepository.get()).thenReturn(config);

        assertThatThrownBy(() -> urlValidator.validate("http://127.0.0.1/webhook"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("blocked IP");
    }

    @Test
    void matchesGlob_regexMetacharsEscaped() {
        // Regex metacharacters in patterns should be treated as literals
        assertThat(urlValidator.matchesGlob("https://example.com/webhook?foo=bar", "https://example.com/webhook?foo=bar")).isTrue();
        assertThat(urlValidator.matchesGlob("https://example.com/webhook(1)", "https://example.com/webhook(1)")).isTrue();
        assertThat(urlValidator.matchesGlob("https://example.com/a", "https://example.com/[a-z]")).isFalse();
    }

    @Test
    void matchesGlob_wildcardsNeverMoveTheEffectiveHost() {
        String rule = "https://*.example.com/*";
        assertThat(urlValidator.matchesGlob("https://attacker.net/a.example.com/x", rule)).isFalse();
        assertThat(urlValidator.matchesGlob("https://attacker.net/?.example.com/x", rule)).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com.attacker.net/x", rule)).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com@attacker.net/x", rule)).isFalse();
        assertThat(urlValidator.matchesGlob("https://attacker.net/x#.example.com/", rule)).isFalse();
        assertThat(urlValidator.matchesGlob("https://attacker.net/a.example.com/x", "*.example.com/*")).isFalse();
    }

    @Test
    void matchesGlob_keepsAcceptingNestedPathsQueriesAndFragments() {
        String rule = "https://*.example.com/*";
        assertThat(urlValidator.matchesGlob("https://hooks.example.com/v1/events", rule)).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/hook?token=1", rule)).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/hook#frag", rule)).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com", rule)).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/hook?token=1", "https://a.example.com/hook")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com/?mode=one", "https://a.example.com/?mode=*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/", "https://a.example.com/?mode=*")).isFalse();
    }

    @Test
    void matchesGlob_comparesSchemePortAndUnicodeHostsByComponent() {
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", "*.example.com/*")).isTrue();
        assertThat(urlValidator.matchesGlob("http://a.example.com/x", "*://*.example.com/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", "http://*.example.com/*")).isFalse();
        assertThat(urlValidator.matchesGlob("http://a.example.com/x", "https://*.example.com/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com:8443/x", "https://*.example.com/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com:8443/x", "https://*.example.com:8443/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com:443/x", "https://*.example.com:*/*")).isTrue();
        assertThat(urlValidator.matchesGlob("http://a.example.com/x", "http://a.example.com/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://[2001:db8::1]/x", "https://[2001:db8::1]/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://hooks.xn--bcher-kva.de/x", "https://*.bücher.de/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", "https://a.example.com:bad/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", "https://")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", " ")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", null)).isFalse();
        assertThat(urlValidator.matchesGlob(null, "https://a.example.com/*")).isFalse();
        assertThat(urlValidator.matchesGlob("not a url", "https://a.example.com/*")).isFalse();
        assertThat(urlValidator.matchesGlob("/relative/path", "https://a.example.com/*")).isFalse();
        assertThat(urlValidator.matchesGlob("ftp://a.example.com/x", "*://a.example.com:*/*")).isFalse();
    }

    @Test
    void matchesGlob_comparesIpv6LiteralsInCanonicalForm() {
        // The same cases as cycles-server-events WebhookUrlGuardTest.patternsRespectOriginAndPathBoundaries.
        assertThat(urlValidator.matchesGlob("https://[2001:db8::1]/", "https://[2001:db8::1]/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://[2001:db8::1]/hooks/item", "https://*/hooks/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://[2001:db8::1]:8443/hooks/item", "https://*/hooks/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://[2001:0db8:0:0::1]/hooks/item", "https://[2001:0DB8:0000::1]/hooks/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://[2001:db8::1]/hooks/item", "https://[2001:0db8::1]/hooks/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://[2001:0db8::1]/hooks/item", "https://[2001:db8::1]/hooks/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://[2001:db8::1]/hooks/item", "https://[2001:db8::2]/hooks/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://[2001:db8::1]/hooks/item", "https://[2001::db8::1]/hooks/*")).isFalse();
        // An IPv4-mapped literal compares as its IPv4 form, as okhttp spells it.
        assertThat(urlValidator.matchesGlob("https://[::ffff:192.0.2.1]/x", "https://192.0.2.1/*")).isTrue();
        assertThat(urlValidator.matchesGlob("https://192.0.2.1/x", "https://[::ffff:c000:201]/*")).isTrue();
        // Spellings Java accepts but okhttp rejects match nothing, on either side.
        assertThat(urlValidator.matchesGlob("https://192.0.2.1/x", "https://[::ffff:192.0.2.01]/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://[::ffff:192.0.2.01]/x", "https://192.0.2.1/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://[::ffff:192.0.2.01]/x", "https://*/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://[2001:db8::00001]/x", "https://*/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://[fe80::1%25eth0]/x", "https://*/*")).isFalse();
    }

    @Test
    void canonicalIpv6_followsRfc5952() {
        assertThat(WebhookUrlValidator.canonicalIpv6("[2001:0DB8:0000:0000:0000:0000:0000:0001]")).isEqualTo("[2001:db8::1]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[::]")).isEqualTo("[::]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[0:0:0:0:0:0:0:1]")).isEqualTo("[::1]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[2001:db8:0:0:1:0:0:0]")).isEqualTo("[2001:db8:0:0:1::]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[1:0:0:2:3:0:0:4]")).isEqualTo("[1::2:3:0:0:4]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[2001:db8:0:1:1:1:1:1]")).isEqualTo("[2001:db8:0:1:1:1:1:1]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[1:0:0:2:0:0:0:3]")).isEqualTo("[1:0:0:2::3]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[fe80::1:0]")).isEqualTo("[fe80::1:0]");
        assertThat(WebhookUrlValidator.canonicalIpv6("[::ffff:192.0.2.1]")).isEqualTo("192.0.2.1");
        assertThat(WebhookUrlValidator.canonicalIpv6("[2001::db8::1]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[example.com]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[1.2.3.4]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[::1")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[fe80::1%eth0]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[::ffff:192.0.2.01]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[2001:db8::00001]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[.::1]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("2001:db8::1]")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[2001:db8::1")).isNull();
        assertThat(WebhookUrlValidator.canonicalIpv6("[::1.2.3.4]")).isEqualTo("[::102:304]");
    }

    @Test
    void matchesGlob_coversEveryComponentBoundary() {
        // Target without a host, or carrying user-info, never matches.
        assertThat(urlValidator.matchesGlob("https:///x", "https://*/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://user@a.example.com/x", "https://*.example.com/*")).isFalse();
        // A pattern without an authority never matches.
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", "https:///x")).isFalse();
        // A pattern without a path means the root path only.
        assertThat(urlValidator.matchesGlob("https://a.example.com/", "https://a.example.com")).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", "https://a.example.com")).isFalse();
        // Path, explicit fragment and empty host labels.
        assertThat(urlValidator.matchesGlob("https://a.example.com/other", "https://a.example.com/hooks/*")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x#v1", "https://a.example.com/*#v1")).isTrue();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x#v2", "https://a.example.com/x#v1")).isFalse();
        assertThat(urlValidator.matchesGlob("https://a.example.com/x", "https://a..example.com/*")).isFalse();
    }

    @Test
    void validate_emptyPatternListAndInvalidCidrEntriesDoNotRestrict() {
        when(configRepository.get()).thenReturn(WebhookSecurityConfig.builder()
            .allowHttp(true).blockedCidrRanges(List.of("10.0.0.0/x", "10.0.0.0/99")).allowedUrlPatterns(List.of()).build());

        urlValidator.validate("http://192.0.2.10/webhook");
    }

    @Test
    void validate_ftpScheme_throws() {
        when(configRepository.get()).thenReturn(configNoCidrBlock(true));

        assertThatThrownBy(() -> urlValidator.validate("ftp://example.com/file"))
            .isInstanceOf(GovernanceException.class)
            .hasMessageContaining("Only HTTP(S) URLs are allowed");
    }

    @Test
    void validateNullSecurityCollectionsUseUnrestrictedDefaults() {
        when(configRepository.get()).thenReturn(WebhookSecurityConfig.builder()
            .allowHttp(true).blockedCidrRanges(null).allowedUrlPatterns(null).build());

        urlValidator.validate("http://192.0.2.10/webhook");
    }

    @Test
    void cidrRangeRecognizesMappedIpv6AndEveryMappedPrefixFailure() throws Exception {
        WebhookUrlValidator.CidrRange range = WebhookUrlValidator.CidrRange.parse("192.0.2.0/24");
        byte[] mapped = new byte[16];
        mapped[10] = (byte) 0xff;
        mapped[11] = (byte) 0xff;
        mapped[12] = (byte) 192;
        mapped[13] = 0;
        mapped[14] = 2;
        mapped[15] = 42;
        java.net.Inet6Address mappedAddress = java.net.Inet6Address.getByAddress(null, mapped, -1);
        assertThat(range.contains(mappedAddress)).isTrue();

        byte[] firstMarkerMissing = mapped.clone();
        firstMarkerMissing[10] = 0;
        assertThat(range.contains(java.net.Inet6Address.getByAddress(null, firstMarkerMissing, -1))).isFalse();
        byte[] secondMarkerMissing = mapped.clone();
        secondMarkerMissing[11] = 0;
        assertThat(range.contains(java.net.Inet6Address.getByAddress(null, secondMarkerMissing, -1))).isFalse();
        byte[] earlyNonZero = mapped.clone();
        earlyNonZero[3] = 1;
        assertThat(range.contains(java.net.Inet6Address.getByAddress(null, earlyNonZero, -1))).isFalse();
    }
}
