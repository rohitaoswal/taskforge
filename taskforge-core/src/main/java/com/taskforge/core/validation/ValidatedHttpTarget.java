package com.taskforge.core.validation;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Objects;

public record ValidatedHttpTarget(URI uri, List<InetAddress> addresses) {

    public ValidatedHttpTarget {
        Objects.requireNonNull(uri, "uri must not be null");
        Objects.requireNonNull(addresses, "addresses must not be null");
        if (addresses.isEmpty()) {
            throw new IllegalArgumentException("addresses must not be empty");
        }
        addresses = List.copyOf(addresses);
    }
}
