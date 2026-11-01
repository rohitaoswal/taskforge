package com.taskforge.core.validation;

import java.net.URI;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

public final class HttpAllowListPolicy {

    private final Set<String> exactHosts;
    private final Set<String> suffixHosts;

    public HttpAllowListPolicy(Collection<String> allowedHosts) {
        Set<String> exact = new LinkedHashSet<>();
        Set<String> suffixes = new LinkedHashSet<>();
        if (allowedHosts != null) {
            for (String rawHost : allowedHosts) {
                if (rawHost == null || rawHost.isBlank()) {
                    continue;
                }
                String normalized =
                        rawHost.trim().toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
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
    }

    public boolean isAllowed(URI uri) {
        if (uri == null || !uri.isAbsolute() || uri.getHost() == null) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return false;
        }
        if (uri.getUserInfo() != null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT).replaceAll("\\.+$", "");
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
}
