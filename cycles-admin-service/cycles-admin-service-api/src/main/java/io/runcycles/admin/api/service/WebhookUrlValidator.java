package io.runcycles.admin.api.service;

import static io.runcycles.admin.api.logging.LogSanitizer.safe;

import io.runcycles.admin.data.exception.GovernanceException;
import io.runcycles.admin.data.repository.WebhookSecurityConfigRepository;
import io.runcycles.admin.model.webhook.WebhookSecurityConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class WebhookUrlValidator {
    private static final Logger LOG = LoggerFactory.getLogger(WebhookUrlValidator.class);
    private final WebhookSecurityConfigRepository configRepository;

    public WebhookUrlValidator(WebhookSecurityConfigRepository configRepository) {
        this.configRepository = configRepository;
    }

    public void validate(String url) {
        if (url == null || url.isBlank()) {
            throw GovernanceException.webhookUrlInvalid(url, "URL is required");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (Exception e) {
            throw GovernanceException.webhookUrlInvalid(url, "Malformed URL");
        }
        WebhookSecurityConfig config = configRepository.get();
        // Check HTTPS requirement
        if (!Boolean.TRUE.equals(config.getAllowHttp()) && !"https".equals(uri.getScheme())) {
            throw GovernanceException.webhookUrlInvalid(url, "HTTPS required");
        }
        if (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme())) {
            throw GovernanceException.webhookUrlInvalid(url, "Only HTTP(S) URLs are allowed");
        }
        // Check host resolution against blocked CIDRs
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw GovernanceException.webhookUrlInvalid(url, "No host in URL");
        }
        // Check resolved IPs against configured blocked CIDR ranges
        List<CidrRange> blockedRanges = parseCidrRanges(config.getBlockedCidrRanges());
        if (!blockedRanges.isEmpty()) {
            try {
                InetAddress[] addresses = InetAddress.getAllByName(host);
                for (InetAddress addr : addresses) {
                    for (CidrRange range : blockedRanges) {
                        if (range.contains(addr)) {
                            throw GovernanceException.webhookUrlInvalid(url,
                                "Resolves to blocked IP: " + addr.getHostAddress());
                        }
                    }
                }
            } catch (UnknownHostException e) {
                throw GovernanceException.webhookUrlInvalid(url, "Cannot resolve hostname: " + host);
            }
        }
        // Check allowed URL patterns
        List<String> patterns = config.getAllowedUrlPatterns();
        if (patterns != null && !patterns.isEmpty()) {
            boolean matched = patterns.stream().anyMatch(p -> matchesGlob(url, p));
            if (!matched) {
                throw GovernanceException.webhookUrlInvalid(url, "URL does not match any allowed pattern");
            }
        }
    }

    private List<CidrRange> parseCidrRanges(List<String> cidrStrings) {
        if (cidrStrings == null || cidrStrings.isEmpty()) {
            return List.of();
        }
        return cidrStrings.stream()
            .filter(s -> s != null)
            .map(CidrRange::parse)
            .filter(r -> r != null)
            .collect(Collectors.toList());
    }

    static class CidrRange {
        private final byte[] network;
        private final int prefixLength;
        private final boolean isIpv4;

        CidrRange(byte[] network, int prefixLength, boolean isIpv4) {
            this.network = network;
            this.prefixLength = prefixLength;
            this.isIpv4 = isIpv4;
        }

        static CidrRange parse(String cidr) {
            try {
                String[] parts = cidr.split("/");
                InetAddress addr = InetAddress.getByName(parts[0]);
                int maxPrefix = addr.getAddress().length * 8;
                int prefix = parts.length > 1 ? Integer.parseInt(parts[1]) : maxPrefix;
                if (prefix < 0 || prefix > maxPrefix) {
                    LOG.warn("Invalid webhook CIDR config skipped: config_field=blocked_cidr_ranges cidr={} prefix_length={} max_prefix_length={}",
                        safe(cidr), prefix, maxPrefix);
                    return null;
                }
                return new CidrRange(addr.getAddress(), prefix, addr instanceof Inet4Address);
            } catch (Exception e) {
                LOG.warn("Invalid webhook CIDR config skipped: config_field=blocked_cidr_ranges cidr={} exception_class={} error={}",
                    safe(cidr), e.getClass().getSimpleName(), safe(e.getMessage()));
                return null;
            }
        }

        boolean contains(InetAddress address) {
            byte[] addrBytes = address.getAddress();
            // Handle IPv4-mapped IPv6 addresses (::ffff:x.x.x.x) against IPv4 CIDR ranges
            if (isIpv4 && address instanceof Inet6Address && addrBytes.length == 16) {
                if (isIpv4Mapped(addrBytes)) {
                    addrBytes = new byte[] { addrBytes[12], addrBytes[13], addrBytes[14], addrBytes[15] };
                } else {
                    return false;
                }
            }
            if (addrBytes.length != network.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            int remainingBits = prefixLength % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (addrBytes[i] != network[i]) {
                    return false;
                }
            }
            if (remainingBits > 0) {
                int mask = (0xFF << (8 - remainingBits)) & 0xFF;
                if ((addrBytes[fullBytes] & mask) != (network[fullBytes] & mask)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean isIpv4Mapped(byte[] ipv6Bytes) {
            // ::ffff:x.x.x.x — bytes 0-9 are 0, bytes 10-11 are 0xFF
            for (int i = 0; i < 10; i++) {
                if (ipv6Bytes[i] != 0) return false;
            }
            return ipv6Bytes[10] == (byte) 0xFF && ipv6Bytes[11] == (byte) 0xFF;
        }
    }

    // The rule authority may contain wildcards, so URI.getHost() cannot parse it directly.
    private static final Pattern RULE_AUTHORITY = Pattern.compile("(\\[[0-9a-fA-F:.]+\\]|[^:@\\[\\]]+)(?::([0-9*]+))?");
    private static final Pattern RULE_SCHEME = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*|\\*)://");

    /**
     * Allowlist glob evaluated per URL component, matching cycles-server-events'
     * delivery-time guard. A whole-URL glob let {@code *} cross the host boundary,
     * so {@code https://attacker.net/a.example.com/x} matched
     * {@code https://*.example.com/*}. A host {@code *} now stays within the host.
     * A path {@code *} spans segments, and a pattern whose path ends in {@code *}
     * without its own query or fragment also accepts any query and fragment.
     * A pattern without a scheme, or with {@code *://}, matches either web scheme.
     */
    boolean matchesGlob(String url, String pattern) {
        if (url == null || pattern == null || pattern.isBlank()) return false;
        try {
            URI target = URI.create(url);
            if (target.getScheme() == null || target.getHost() == null || target.getRawUserInfo() != null) return false;
            String scheme = target.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!"https".equals(scheme) && !"http".equals(scheme)) return false;
            var ruleScheme = RULE_SCHEME.matcher(pattern);
            String remainder = pattern;
            if (ruleScheme.find()) {
                String declared = ruleScheme.group(1);
                if (!"*".equals(declared) && !scheme.equalsIgnoreCase(declared)) return false;
                remainder = pattern.substring(ruleScheme.end());
            }
            URI rule = URI.create(scheme + "://" + remainder);
            if (rule.getRawAuthority() == null) return false;
            var authority = RULE_AUTHORITY.matcher(rule.getRawAuthority());
            if (!authority.matches()) return false;
            String hostPattern = asciiHostPattern(authority.group(1));
            int defaultPort = "https".equals(scheme) ? 443 : 80;
            int port = target.getPort() == -1 ? defaultPort : target.getPort();
            String portPattern = authority.group(2) == null ? Integer.toString(defaultPort) : authority.group(2);
            // A URI with an authority always has a (possibly empty) raw path.
            String rulePath = rule.getRawPath().isEmpty() ? "/" : rule.getRawPath();
            String targetPath = target.getRawPath().isEmpty() ? "/" : target.getRawPath();
            boolean openTail = rulePath.endsWith("*");
            String queryPattern = rule.getRawQuery() == null && openTail ? "*" : rule.getRawQuery();
            String fragmentPattern = rule.getRawFragment() == null && openTail ? "*" : rule.getRawFragment();
            return glob(target.getHost().toLowerCase(java.util.Locale.ROOT), hostPattern)
                    && glob(Integer.toString(port), portPattern)
                    && glob(targetPath, rulePath)
                    && optionalGlob(target.getRawQuery(), queryPattern)
                    && optionalGlob(target.getRawFragment(), fragmentPattern);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    /** Lowercase and punycode each literal label; wildcard labels stay as written. */
    private static String asciiHostPattern(String host) {
        if (host.startsWith("[")) return host.toLowerCase(java.util.Locale.ROOT);
        String[] labels = host.split("\\.", -1);
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i];
            if (!label.contains("*") && !label.isEmpty()) {
                label = java.net.IDN.toASCII(label, java.net.IDN.ALLOW_UNASSIGNED);
            }
            labels[i] = label.toLowerCase(java.util.Locale.ROOT);
        }
        return String.join(".", labels);
    }

    /** A {@code *} query or fragment rule also accepts a URL that has none. */
    private static boolean optionalGlob(String value, String pattern) {
        return "*".equals(pattern) || glob(value, pattern);
    }

    private static boolean glob(String value, String pattern) {
        if (value == null || pattern == null) return value == pattern;
        String regex = java.util.Arrays.stream(pattern.split("\\*", -1))
                .map(Pattern::quote).collect(Collectors.joining(".*"));
        return value.matches(regex);
    }
}
