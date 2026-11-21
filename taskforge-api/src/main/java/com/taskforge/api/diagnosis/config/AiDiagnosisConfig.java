package com.taskforge.api.diagnosis.config;

import com.taskforge.api.diagnosis.model.DiagnosisModel;
import com.taskforge.api.diagnosis.model.SpringAiDiagnosisModel;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.ollama.management.ModelManagementOptions;

@Configuration
@EnableConfigurationProperties(AiDiagnosisProperties.class)
public class AiDiagnosisConfig {

    @Bean
    @ConditionalOnProperty(prefix = "taskforge.ai", name = "enabled", havingValue = "true")
    public DiagnosisModel diagnosisModel(AiDiagnosisProperties properties) {
        Duration timeout = properties.timeout();
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(timeout).build();

        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(timeout);

        JdkClientHttpConnector connector = new JdkClientHttpConnector(httpClient);
        connector.setReadTimeout(timeout);

        OllamaApi ollamaApi =
                OllamaApi.builder()
                        .baseUrl(properties.baseUrl())
                        .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                        .webClientBuilder(WebClient.builder().clientConnector(connector))
                        .build();
        OllamaChatOptions options =
                OllamaChatOptions.builder()
                        .model(properties.model())
                        .temperature(0.1)
                        .numPredict(properties.maxOutputTokens())
                        .toolCallbacks(java.util.List.of())
                        .build();
        RetryTemplate noRetry =
                new RetryTemplate(RetryPolicy.builder().maxRetries(0).build());
        OllamaChatModel chatModel =
                OllamaChatModel.builder()
                        .ollamaApi(ollamaApi)
                        .options(options)
                        .observationRegistry(ObservationRegistry.NOOP)
                        .modelManagementOptions(
                                ModelManagementOptions.builder()
                                        .pullModelStrategy(
                                                org.springframework.ai.ollama.management
                                                        .PullModelStrategy.NEVER)
                                        .timeout(timeout)
                                        .maxRetries(0)
                                        .build())
                        .retryTemplate(noRetry)
                        .build();
        return new SpringAiDiagnosisModel(chatModel, properties.model());
    }

    @Bean(destroyMethod = "shutdownNow")
    @ConditionalOnProperty(prefix = "taskforge.ai", name = "enabled", havingValue = "true")
    public ExecutorService diagnosisExecutor(AiDiagnosisProperties properties) {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory =
                runnable -> {
                    Thread thread = new Thread(runnable, "taskforge-ai-" + counter.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                };
        return new ThreadPoolExecutor(
                properties.maxConcurrentCalls(),
                properties.maxConcurrentCalls(),
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(properties.maxQueuedCalls()),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
    }
}
