package com.taskforge.core.validation;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

@FunctionalInterface
public interface HostResolver {

    List<InetAddress> resolve(String hostname) throws UnknownHostException;

    static HostResolver system() {
        return hostname -> List.of(InetAddress.getAllByName(hostname));
    }
}
