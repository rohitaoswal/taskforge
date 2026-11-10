package com.taskforge.api.support;

import com.taskforge.core.validation.HostResolver;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration
public class TestHostResolverConfig {

    @Bean
    @Primary
    public HostResolver testHostResolver() {
        return host -> {
            if ("api.example.com".equals(host)
                    || "example.com".equals(host)
                    || (host.endsWith(".allowed.example.com")
                            && host.length() > ".allowed.example.com".length())) {
                return List.of(InetAddress.getByName("93.184.216.34"));
            }
            throw new UnknownHostException(host);
        };
    }
}
