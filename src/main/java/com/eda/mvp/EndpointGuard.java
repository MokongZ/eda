package com.eda.mvp;

import com.eda.config.MvpProperties;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.function.Function;

/**
 * Server-owned outbound endpoint & credential reference guard.
 * Default-deny: empty allowlist refuses all connections; resolved IPs are classified and pinned
 * to prevent SSRF, cloud IMDS access, and DNS rebinding TOCTOU.
 */
public final class EndpointGuard {
    private static final String CREDENTIAL_REF_PATTERN = "[A-Z][A-Z0-9_]{2,127}";
    private static final String HOSTNAME_OR_IPV4_PATTERN = "[A-Za-z0-9._-]{1,253}";
    private static final String IPV6_LITERAL_PATTERN = "[0-9A-Fa-f:.]{2,45}";

    public enum AddressKind {
        GLOBAL,
        INTERNAL,
        FORBIDDEN
    }

    public record PinnedEndpoint(String originalHost, InetAddress pinnedAddress, int port) {
        public String dialUriHost() {
            return formatUriHost(pinnedAddress.getHostAddress());
        }
    }

    private final MvpProperties props;
    private final boolean allowPlainLoopback;
    private final Function<String, String> envResolver;
    private final Function<String, InetAddress[]> dnsResolver;

    public EndpointGuard(MvpProperties props, boolean fixtureMode, Function<String, String> envResolver) {
        this(props, fixtureMode, envResolver, EndpointGuard::systemResolve);
    }

    EndpointGuard(
            MvpProperties props,
            boolean fixtureMode,
            Function<String, String> envResolver,
            Function<String, InetAddress[]> dnsResolver
    ) {
        this.props = Objects.requireNonNull(props);
        this.allowPlainLoopback = fixtureMode || props.allowPlainLoopbackHttp();
        this.envResolver = Objects.requireNonNull(envResolver);
        this.dnsResolver = Objects.requireNonNull(dnsResolver);
    }

    private static InetAddress[] systemResolve(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("endpoint host resolution failed");
        }
    }

    public static String normalizeHost(String raw) {
        if (raw == null) throw new IllegalArgumentException("host required");
        String trimmed = raw.strip();
        if (trimmed.isEmpty() || trimmed.length() > 255) {
            throw new IllegalArgumentException("invalid endpoint host");
        }
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            String inner = trimmed.substring(1, trimmed.length() - 1);
            if (!inner.contains(":") || !inner.matches(IPV6_LITERAL_PATTERN)) {
                throw new IllegalArgumentException("invalid bracketed IPv6 literal");
            }
            return inner.toLowerCase(Locale.ROOT);
        }
        if (trimmed.contains(":")) {
            if (!trimmed.matches(IPV6_LITERAL_PATTERN)) {
                throw new IllegalArgumentException("invalid IPv6 literal");
            }
            return trimmed.toLowerCase(Locale.ROOT);
        }
        if (!trimmed.matches(HOSTNAME_OR_IPV4_PATTERN) || trimmed.startsWith(".") || trimmed.endsWith(".") || trimmed.contains("..")) {
            throw new IllegalArgumentException("invalid endpoint host");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    public static String formatUriHost(String host) {
        String normalized = normalizeHost(host);
        return normalized.contains(":") ? "[" + normalized + "]" : normalized;
    }

    public static boolean isNumericIpLiteral(String normalizedHost) {
        if (normalizedHost.contains(":")) {
            return normalizedHost.matches(IPV6_LITERAL_PATTERN);
        }
        return normalizedHost.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
    }

    public List<String> allowedEndpoints() {
        return props.allowedEndpoints();
    }

    public List<String> configuredCredentialRefs() {
        List<String> keys = new ArrayList<>(props.credentials().keySet());
        Collections.sort(keys);
        return Collections.unmodifiableList(keys);
    }

    public PinnedEndpoint checkTcpEndpoint(String rawHost, int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("invalid endpoint port");
        }
        String host = normalizeHost(rawHost);
        List<String> rules = props.allowedEndpoints();
        if (rules.isEmpty()) {
            throw new IllegalArgumentException("outbound endpoint denied: allowlist is empty");
        }
        InetAddress[] resolved = dnsResolver.apply(host);
        if (resolved == null || resolved.length == 0) {
            throw new IllegalArgumentException("endpoint host resolved to zero addresses");
        }
        for (InetAddress addr : resolved) {
            if (addr == null || classifyAddress(addr) == AddressKind.FORBIDDEN) {
                throw new IllegalArgumentException("endpoint address class forbidden");
            }
        }
        boolean hostMatched = matchesRule(rules, host, port);
        boolean allIpsMatched = Arrays.stream(resolved).allMatch(a -> matchesIpRule(rules, a, port));
        if (!hostMatched && !allIpsMatched) {
            throw new IllegalArgumentException("endpoint not permitted by server allowlist");
        }
        // Prevent DNS rebinding: if matched by hostname, forbid resolving to any non-global IP unless every IP is explicitly allowlisted
        if (!allIpsMatched) {
            for (InetAddress addr : resolved) {
                if (classifyAddress(addr) != AddressKind.GLOBAL) {
                    throw new IllegalArgumentException("resolved internal/loopback/private IP must be explicitly allowlisted");
                }
            }
        }
        return new PinnedEndpoint(host, resolved[0], port);
    }

    public PinnedEndpoint checkHttpEndpoint(String scheme, String rawHost, int port) {
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException("unsupported HTTP scheme");
        }
        String host = normalizeHost(rawHost);
        PinnedEndpoint pinned = checkTcpEndpoint(host, port);
        if ("http".equals(scheme)) {
            boolean strictLoopbackHost = "127.0.0.1".equals(host) || "::1".equals(host) || "0:0:0:0:0:0:0:1".equals(host);
            if (!strictLoopbackHost || !pinned.pinnedAddress().isLoopbackAddress() || !allowPlainLoopback) {
                throw new IllegalArgumentException("plain HTTP is allowed only on explicitly enabled numeric loopback");
            }
        }
        return pinned;
    }

    public static AddressKind classifyAddress(InetAddress addr) {
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            return classifyIpv4Bytes(raw, 0);
        }
        if (raw.length == 16) {
            // Unwrap IPv4-mapped IPv6 ::ffff:0:0/96
            if (isZeroPrefix(raw, 10) && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                return classifyIpv4Bytes(raw, 12);
            }
            // Unwrap RFC 6052 NAT64 well-known prefix 64:ff9b::/96
            if ((raw[0] & 0xFF) == 0x00 && (raw[1] & 0xFF) == 0x64
                    && (raw[2] & 0xFF) == 0xFF && (raw[3] & 0xFF) == 0x9B
                    && isZeroRange(raw, 4, 12)) {
                AddressKind embedded = classifyIpv4Bytes(raw, 12);
                return embedded == AddressKind.FORBIDDEN ? AddressKind.FORBIDDEN : AddressKind.INTERNAL;
            }
            // Unspecified ::/128
            if (isZeroPrefix(raw, 16)) {
                return AddressKind.FORBIDDEN;
            }
            // Loopback ::1/128
            if (isZeroPrefix(raw, 15) && (raw[15] & 0xFF) == 1) {
                return AddressKind.INTERNAL;
            }
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            // Multicast ff00::/8 or Link-local fe80::/10
            if (b0 == 0xFF || (b0 == 0xFE && (b1 & 0xC0) == 0x80)) {
                return AddressKind.FORBIDDEN;
            }
            // AWS EC2 IPv6 IMDS fd00:ec2::254
            if (b0 == 0xFD && b1 == 0x00 && (raw[2] & 0xFF) == 0x0E && (raw[3] & 0xFF) == 0xC2
                    && isZeroRange(raw, 4, 14) && (raw[14] & 0xFF) == 0x02 && (raw[15] & 0xFF) == 0x54) {
                return AddressKind.FORBIDDEN;
            }
            // RFC 4193 Unique Local fc00::/7 or deprecated site-local fec0::/10
            if ((b0 & 0xFE) == 0xFC || (b0 == 0xFE && (b1 & 0xC0) == 0xC0)) {
                return AddressKind.INTERNAL;
            }
            // Documentation 2001:db8::/32 or IPv4-compatible ::/96
            if ((b0 == 0x20 && b1 == 0x01 && (raw[2] & 0xFF) == 0x0D && (raw[3] & 0xFF) == 0xB8)
                    || isZeroPrefix(raw, 12)) {
                return AddressKind.INTERNAL;
            }
            if (addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
                return AddressKind.FORBIDDEN;
            }
            if (addr.isLoopbackAddress() || addr.isSiteLocalAddress()) {
                return AddressKind.INTERNAL;
            }
            return AddressKind.GLOBAL;
        }
        return AddressKind.FORBIDDEN;
    }

    private static AddressKind classifyIpv4Bytes(byte[] b, int off) {
        int b0 = b[off] & 0xFF;
        int b1 = b[off + 1] & 0xFF;
        int b2 = b[off + 2] & 0xFF;
        // 0.0.0.0/8 ("this network", aliases localhost on Linux/macOS), 169.254.0.0/16 (link-local & cloud IMDS),
        // 224.0.0.0/4 (multicast), 240.0.0.0/4 (reserved & 255.255.255.255 broadcast)
        if (b0 == 0 || (b0 == 169 && b1 == 254) || b0 >= 224) {
            return AddressKind.FORBIDDEN;
        }
        // 127.0.0.0/8 loopback, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16 RFC1918,
        // 100.64.0.0/10 CGNAT (incl. Alibaba IMDS 100.100.100.200),
        // 192.0.0.0/24, 192.0.2.0/24, 198.18.0.0/15, 198.51.100.0/24, 203.0.113.0/24
        if (b0 == 127
                || b0 == 10
                || (b0 == 172 && (b1 >= 16 && b1 <= 31))
                || (b0 == 192 && b1 == 168)
                || (b0 == 100 && (b1 >= 64 && b1 <= 127))
                || (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2))
                || (b0 == 198 && (b1 == 18 || b1 == 19))
                || (b0 == 198 && b1 == 51 && b2 == 100)
                || (b0 == 203 && b1 == 0 && b2 == 113)) {
            return AddressKind.INTERNAL;
        }
        return AddressKind.GLOBAL;
    }

    private static boolean isZeroPrefix(byte[] b, int len) {
        return isZeroRange(b, 0, len);
    }

    private static boolean isZeroRange(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) return false;
        }
        return true;
    }

    private static boolean matchesIpRule(List<String> rules, InetAddress addr, int port) {
        String hostAddr = addr.getHostAddress();
        int pct = hostAddr.indexOf('%');
        if (pct > 0) hostAddr = hostAddr.substring(0, pct);
        if (matchesRule(rules, hostAddr, port)) return true;
        if (addr.isLoopbackAddress() && addr.getAddress().length == 16) {
            return matchesRule(rules, "::1", port);
        }
        return false;
    }

    private static boolean matchesRule(List<String> rules, String targetHost, int port) {
        String normTarget = targetHost.toLowerCase(Locale.ROOT);
        for (String raw : rules) {
            if (raw == null || raw.isBlank()) continue;
            String rule = raw.strip().toLowerCase(Locale.ROOT);
            int lastColon = rule.lastIndexOf(':');
            if (lastColon <= 0 || lastColon == rule.length() - 1) continue;
            String ruleHostPart = rule.substring(0, lastColon);
            String rulePortPart = rule.substring(lastColon + 1);
            if (ruleHostPart.startsWith("[") && ruleHostPart.endsWith("]")) {
                ruleHostPart = ruleHostPart.substring(1, ruleHostPart.length() - 1);
            }
            boolean portMatches = rulePortPart.equals(Integer.toString(port))
                    || ("*".equals(rulePortPart) && ("127.0.0.1".equals(ruleHostPart) || "::1".equals(ruleHostPart)));
            if (!portMatches) continue;
            if (ruleHostPart.equals(normTarget)) return true;
            if ("::1".equals(ruleHostPart) && "0:0:0:0:0:0:0:1".equals(normTarget)) return true;
        }
        return false;
    }

    public static void validateCredentialRef(String credentialRef) {
        if (credentialRef == null || !credentialRef.matches(CREDENTIAL_REF_PATTERN)) {
            throw new IllegalArgumentException("credentialRef must match " + CREDENTIAL_REF_PATTERN);
        }
    }

    public String resolveSecret(String credentialRef) {
        validateCredentialRef(credentialRef);
        String val = props.credentials().get(credentialRef);
        if (val == null || val.isEmpty()) {
            val = envResolver.apply(credentialRef);
        }
        if (val == null || val.isEmpty() || val.length() > 2048) {
            throw new IllegalArgumentException("referenced credential slot is not configured on server");
        }
        return val;
    }
}
