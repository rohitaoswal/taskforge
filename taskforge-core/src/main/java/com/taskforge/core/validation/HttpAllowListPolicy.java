package com.taskforge.core.validation;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public final class HttpAllowListPolicy {

    private static final byte[] METADATA_IPV6_FD00_EC2 =
            new byte[] {
                (byte) 0xfd, 0, 0x0e, (byte) 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54
            };
    private static final byte[] METADATA_IPV6_FD20_CE =
            new byte[] {
                (byte) 0xfd, 0x20, 0x00, (byte) 0xce, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54
            };

    private final Set<String> exactHosts;
    private final Set<String> suffixHosts;
    private final boolean allowPrivateTargets;
    private final boolean allowAnyPublicHost;
    private final HostResolver hostResolver;

    public HttpAllowListPolicy(Collection<String> allowedHosts) {
        this(allowedHosts, false, false, HostResolver.system());
    }

    public HttpAllowListPolicy(Collection<String> allowedHosts, boolean allowPrivateTargets) {
        this(allowedHosts, allowPrivateTargets, false, HostResolver.system());
    }

    public HttpAllowListPolicy(
            Collection<String> allowedHosts,
            boolean allowPrivateTargets,
            HostResolver hostResolver) {
        this(allowedHosts, allowPrivateTargets, false, hostResolver);
    }

    public HttpAllowListPolicy(
            Collection<String> allowedHosts,
            boolean allowPrivateTargets,
            boolean allowAnyPublicHost,
            HostResolver hostResolver) {
        Set<String> exact = new LinkedHashSet<>();
        Set<String> suffixes = new LinkedHashSet<>();
        if (allowedHosts != null) {
            for (String rawHost : allowedHosts) {
                if (rawHost == null || rawHost.isBlank()) {
                    continue;
                }
                String normalized = normalizeHost(rawHost.trim());
                if (normalized.startsWith(".")) {
                    if (normalized.length() > 1) {
                        suffixes.add(normalized);
                    }
                } else {
                    exact.add(normalized);
                }
            }
        }
        this.exactHosts = Set.copyOf(exact);
        this.suffixHosts = Set.copyOf(suffixes);
        this.allowPrivateTargets = allowPrivateTargets;
        this.allowAnyPublicHost = allowAnyPublicHost;
        this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver must not be null");
    }

    public boolean allowsPrivateTargets() {
        return allowPrivateTargets;
    }

    public boolean allowsAnyPublicHost() {
        return allowAnyPublicHost;
    }

    public boolean isAllowed(URI uri) {
        try {
            validate(uri);
            return true;
        } catch (HttpTargetDeniedException exception) {
            return false;
        }
    }

    public ValidatedHttpTarget validate(URI uri) {
        if (uri == null || !uri.isAbsolute() || uri.getHost() == null) {
            throw denied("HTTP target must be an absolute URL with a host");
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw denied("HTTP target must use http or https");
        }
        if (uri.getUserInfo() != null) {
            throw denied("HTTP target must not contain embedded credentials");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw denied("HTTP target port must be between 1 and 65535");
        }

        String host = normalizeHost(uri.getHost());
        if (!allowAnyPublicHost && !isHostAllowListed(host)) {
            throw denied("HTTP target host is not allow-listed: " + host);
        }

        List<InetAddress> addresses = resolve(host);
        if (addresses.isEmpty()) {
            throw denied("HTTP target host resolved to no addresses: " + host);
        }
        for (InetAddress address : addresses) {
            String blockedReason = blockedReason(address);
            if (blockedReason != null) {
                throw denied(
                        "HTTP target "
                                + host
                                + " resolves to blocked address "
                                + address.getHostAddress()
                                + " ("
                                + blockedReason
                                + ")");
            }
        }
        return new ValidatedHttpTarget(uri, addresses);
    }

    private List<InetAddress> resolve(String host) {
        try {
            if (isIpLiteral(host)) {
                return List.of(InetAddress.getByName(host));
            }
            List<InetAddress> resolved = hostResolver.resolve(host);
            return resolved == null ? List.of() : new ArrayList<>(resolved);
        } catch (UnknownHostException exception) {
            throw new HttpTargetDeniedException(
                    "HTTP target host could not be resolved: " + host, exception);
        }
    }

    private boolean isHostAllowListed(String host) {
        if (exactHosts.contains(host)) {
            return true;
        }
        for (String suffix : suffixHosts) {
            if (host.endsWith(suffix) && host.length() > suffix.length()) {
                return true;
            }
        }
        return false;
    }

    private String blockedReason(InetAddress address) {
        if (address.isAnyLocalAddress()) {
            return "unspecified address";
        }
        if (address.isMulticastAddress()) {
            return "multicast address";
        }
        if (address.isLinkLocalAddress()) {
            return "link-local or cloud-metadata address";
        }
        byte[] bytes = address.getAddress();
        if (isKnownMetadataIpv6(bytes)) {
            return "cloud-metadata address";
        }
        if (bytes.length == 16 && isIpv4Mapped(bytes)) {
            return blockedIpv4(bytes, 12);
        }
        if (address instanceof Inet4Address) {
            return blockedIpv4(bytes, 0);
        }
        return blockedIpv6(address, bytes);
    }

    private String blockedIpv4(byte[] bytes, int offset) {
        int first = Byte.toUnsignedInt(bytes[offset]);
        int second = Byte.toUnsignedInt(bytes[offset + 1]);
        if (first == 169 && second == 254) {
            return "link-local or cloud-metadata address";
        }
        if (!allowPrivateTargets) {
            if (first == 127) {
                return "loopback address";
            }
            if (first == 10
                    || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && second == 168)) {
                return "private address";
            }
            if (first == 100 && second >= 64 && second <= 127) {
                return "carrier-grade NAT address";
            }
        }
        if (first == 0) {
            return "reserved address";
        }
        if (first == 192 && second == 0 && Byte.toUnsignedInt(bytes[offset + 2]) == 0) {
            return "reserved address";
        }
        if (first == 192 && second == 0 && Byte.toUnsignedInt(bytes[offset + 2]) == 2) {
            return "documentation address";
        }
        if (first == 198 && (second == 18 || second == 19)) {
            return "benchmarking address";
        }
        if (first == 198
                && second == 51
                && Byte.toUnsignedInt(bytes[offset + 2]) == 100) {
            return "documentation address";
        }
        if (first == 203 && second == 0 && Byte.toUnsignedInt(bytes[offset + 2]) == 113) {
            return "documentation address";
        }
        if (first >= 224) {
            return first >= 240 ? "reserved address" : "multicast address";
        }
        return null;
    }

    private String blockedIpv6(InetAddress address, byte[] bytes) {
        if (address.isLoopbackAddress()) {
            return allowPrivateTargets ? null : "loopback address";
        }
        if (address.isSiteLocalAddress()) {
            return allowPrivateTargets ? null : "private address";
        }
        int first = Byte.toUnsignedInt(bytes[0]);
        int second = Byte.toUnsignedInt(bytes[1]);
        if ((first & 0xfe) == 0xfc) {
            return allowPrivateTargets ? null : "unique-local private address";
        }
        if (first == 0x20 && second == 0x01 && bytes[2] == 0x0d && bytes[3] == (byte) 0xb8) {
            return "documentation address";
        }
        if (first == 0x20 && second == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x02) {
            return "benchmarking address";
        }
        if (first == 0x20 && second == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x00) {
            return "Teredo address";
        }
        if (first == 0x20 && second == 0x02) {
            return "6to4 address";
        }
        if (first == 0x01 && second == 0x00
                && bytes[2] == 0 && bytes[3] == 0
                && bytes[4] == 0 && bytes[5] == 0
                && bytes[6] == 0 && bytes[7] == 0) {
            return "discard-only address";
        }
        if (first == 0x00 && second == 0x64 && bytes[2] == (byte) 0xff && bytes[3] == (byte) 0x9b) {
            return "NAT64 address";
        }
        if (first == 0 && second == 0) {
            return "IPv4-compatible address";
        }
        return null;
    }

    private static boolean isIpv4Mapped(byte[] bytes) {
        for (int index = 0; index < 10; index++) {
            if (bytes[index] != 0) {
                return false;
            }
        }
        return bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff;
    }

    private static boolean isKnownMetadataIpv6(byte[] bytes) {
        return java.util.Arrays.equals(bytes, METADATA_IPV6_FD00_EC2)
                || java.util.Arrays.equals(bytes, METADATA_IPV6_FD20_CE);
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int index = 0; index < part.length(); index++) {
                if (!Character.isDigit(part.charAt(index))) {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeHost(String host) {
        String normalized = host.toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private static HttpTargetDeniedException denied(String message) {
        return new HttpTargetDeniedException(message);
    }
}
