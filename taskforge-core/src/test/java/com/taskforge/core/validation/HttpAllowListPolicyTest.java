package com.taskforge.core.validation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.Inet6Address;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HttpAllowListPolicyTest {

    private static final InetAddress PUBLIC_V4 = address("93.184.216.34");
    private static final InetAddress PUBLIC_V6 = address("2606:2800:220:1:248:1893:25c8:1946");

    @Test
    void allowsExactHostsAndExplicitSuffixesOnly() {
        HttpAllowListPolicy policy =
                policy(Map.of("api.example.com", List.of(PUBLIC_V4), "jobs.allowed.example.com", List.of(PUBLIC_V6)));

        assertTrue(policy.isAllowed(URI.create("https://api.example.com/hook")));
        assertTrue(policy.isAllowed(URI.create("http://jobs.allowed.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("https://other.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("https://evil-allowed.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("ftp://api.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("https://user@api.example.com/hook")));
        assertFalse(policy.isAllowed(URI.create("https://api.example.com:99999/hook")));
        assertFalse(policy.isAllowed(URI.create("https://api.example.com:0/hook")));
    }

    @Test
    void deniesByDefaultAndRejectsEveryBlockedAddressFamily() {
        assertFalse(new HttpAllowListPolicy(List.of("api.example.com")).allowsPrivateTargets());
        assertRejected("https://api.example.com", address("127.0.0.1"));
        assertRejected("https://api.example.com", address("10.0.0.5"));
        assertRejected("https://api.example.com", address("172.16.0.5"));
        assertRejected("https://api.example.com", address("192.168.1.5"));
        assertRejected("https://api.example.com", address("169.254.169.254"));
        assertRejected("https://api.example.com", address("::1"));
        assertRejected("https://api.example.com", address("fc00::1"));
        assertRejected("https://api.example.com", address("0.0.0.0"));
    }

    @Test
    void requiresEveryResolvedAddressToBePublic() {
        HttpAllowListPolicy policy =
                policy(Map.of("api.example.com", List.of(PUBLIC_V4, address("127.0.0.1"))));

        assertFalse(policy.isAllowed(URI.create("https://api.example.com/hook")));
    }

    @Test
    void rejectsIpv4MappedIpv6LinkLocalAndMetadataAddresses() throws Exception {
        byte[] mappedLoopback = mappedV4(127, 0, 0, 1);
        byte[] mappedMetadata = mappedV4(169, 254, 169, 254);

        HttpAllowListPolicy loopbackPolicy =
                policy(Map.of("api.example.com", List.of(Inet6Address.getByAddress("mapped", mappedLoopback, -1))));
        HttpAllowListPolicy metadataPolicy =
                policy(Map.of("api.example.com", List.of(Inet6Address.getByAddress("mapped", mappedMetadata, -1))));

        assertFalse(loopbackPolicy.isAllowed(URI.create("https://api.example.com/hook")));
        assertFalse(metadataPolicy.isAllowed(URI.create("https://api.example.com/hook")));
    }

    @Test
    void privateTestFlagAllowsLocalTargetsButNeverCloudMetadataOrLinkLocal() {
        HttpAllowListPolicy policy =
                new HttpAllowListPolicy(
                        List.of("api.example.com"),
                        true,
                        host ->
                                switch (host) {
                                    case "loopback.example.com" -> List.of(address("127.0.0.1"));
                                    case "private.example.com" -> List.of(address("10.0.0.1"));
                                    case "api.example.com" -> List.of(PUBLIC_V4);
                                    default -> List.of();
                                });
        HttpAllowListPolicy metadataPolicy =
                new HttpAllowListPolicy(
                        List.of("metadata.example.com"),
                        true,
                        host -> List.of(address("169.254.169.254")));

        assertTrue(policy.allowsPrivateTargets());
        assertTrue(
                new HttpAllowListPolicy(
                                List.of("local.example.com"),
                                true,
                                host -> List.of(address("127.0.0.1")))
                        .isAllowed(URI.create("http://local.example.com/")));
        assertTrue(
                new HttpAllowListPolicy(
                                List.of("private.example.com"),
                                true,
                                host -> List.of(address("10.0.0.1")))
                        .isAllowed(URI.create("http://private.example.com/")));
        assertFalse(metadataPolicy.isAllowed(URI.create("http://metadata.example.com/")));
        assertFalse(
                new HttpAllowListPolicy(
                                List.of("link-local.example.com"),
                                true,
                                host -> List.of(address("fe80::1")))
                        .isAllowed(URI.create("http://link-local.example.com/")));
    }

    @Test
    void failsClosedWhenResolutionFails() {
        HttpAllowListPolicy policy =
                new HttpAllowListPolicy(
                        List.of("api.example.com"),
                        false,
                        host -> {
                            throw new java.net.UnknownHostException(host);
                        });

        assertThrows(
                HttpTargetDeniedException.class,
                () -> policy.validate(URI.create("https://api.example.com/hook")));
    }

    @Test
    void allowsAnArbitraryPublicHostOnlyWhenTheFlagIsEnabled() {
        HostResolver resolver = host -> List.of(PUBLIC_V4);
        HttpAllowListPolicy allowListMode =
                new HttpAllowListPolicy(List.of("api.example.com"), false, false, resolver);
        HttpAllowListPolicy anyPublicHostMode =
                new HttpAllowListPolicy(List.of(), false, true, resolver);

        assertFalse(allowListMode.allowsAnyPublicHost());
        assertFalse(allowListMode.isAllowed(URI.create("https://arbitrary.example.net/hook")));

        assertTrue(anyPublicHostMode.allowsAnyPublicHost());
        assertTrue(anyPublicHostMode.isAllowed(URI.create("https://arbitrary.example.net/hook")));
    }

    @Test
    void rejectsPrivateAndReservedAddressesInBothModes() throws Exception {
        List<InetAddress> blocked =
                List.of(
                        address("127.0.0.1"),
                        address("10.0.0.5"),
                        address("172.16.0.5"),
                        address("192.168.1.5"),
                        address("169.254.169.254"),
                        address("::1"),
                        address("fc00::1"),
                        address("fe80::1"),
                        address("0.0.0.0"),
                        address("224.0.0.1"),
                        address("240.0.0.1"),
                        Inet6Address.getByAddress("mapped-loopback", mappedV4(127, 0, 0, 1), -1),
                        Inet6Address.getByAddress("mapped-metadata", mappedV4(169, 254, 169, 254), -1));
        for (InetAddress resolved : blocked) {
            HttpAllowListPolicy allowListMode =
                    new HttpAllowListPolicy(
                            List.of("api.example.com"), false, false, host -> List.of(resolved));
            HttpAllowListPolicy anyPublicHostMode =
                    new HttpAllowListPolicy(
                            List.of(), false, true, host -> List.of(resolved));

            assertFalse(
                    allowListMode.isAllowed(URI.create("https://api.example.com/hook")),
                    "allow-list mode accepted " + resolved.getHostAddress());
            assertFalse(
                    anyPublicHostMode.isAllowed(URI.create("https://api.example.com/hook")),
                    "any-public-host mode accepted " + resolved.getHostAddress());
        }
    }

    private static void assertRejected(String url, InetAddress resolved) {
        HttpAllowListPolicy policy = policy(Map.of("api.example.com", List.of(resolved)));
        assertFalse(policy.isAllowed(URI.create(url)), resolved.getHostAddress());
    }

    private static HttpAllowListPolicy policy(Map<String, List<InetAddress>> addresses) {
        return new HttpAllowListPolicy(
                List.of("api.example.com", ".allowed.example.com"),
                false,
                host -> addresses.getOrDefault(host, List.of()));
    }

    private static InetAddress address(String value) {
        try {
            return InetAddress.getByName(value);
        } catch (java.net.UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static byte[] mappedV4(int a, int b, int c, int d) {
        byte[] bytes = new byte[16];
        bytes[10] = (byte) 0xff;
        bytes[11] = (byte) 0xff;
        bytes[12] = (byte) a;
        bytes[13] = (byte) b;
        bytes[14] = (byte) c;
        bytes[15] = (byte) d;
        return bytes;
    }
}
