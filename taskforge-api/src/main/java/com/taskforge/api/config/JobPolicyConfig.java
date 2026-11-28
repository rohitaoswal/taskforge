package com.taskforge.api.config;

import com.taskforge.core.validation.HttpAllowListPolicy;
import com.taskforge.core.validation.HostResolver;
import com.taskforge.core.validation.JobConfigurationValidator;
import com.taskforge.core.validation.SecretRedactor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(HttpAllowListProperties.class)
public class JobPolicyConfig {

    @Bean
    public HostResolver httpHostResolver() {
        return HostResolver.system();
    }

    @Bean
    public HttpAllowListPolicy httpAllowListPolicy(
            HttpAllowListProperties properties, HostResolver hostResolver) {
        return new HttpAllowListPolicy(
                properties.allowedHosts(),
                properties.allowPrivateTargets(),
                properties.allowAnyPublicHost(),
                hostResolver);
    }

    @Bean
    public JobConfigurationValidator jobConfigurationValidator(
            HttpAllowListPolicy httpAllowListPolicy) {
        return new JobConfigurationValidator(httpAllowListPolicy);
    }

    @Bean
    public SecretRedactor secretRedactor() {
        return new SecretRedactor();
    }
}
