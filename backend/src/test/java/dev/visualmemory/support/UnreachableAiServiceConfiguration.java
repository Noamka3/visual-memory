package dev.visualmemory.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;

/**
 * Points the backend at a closed loopback port, so integration tests never reach a locally
 * running ai-service (e.g. the development one on port 8000).
 */
@TestConfiguration(proxyBeanMethods = false)
public class UnreachableAiServiceConfiguration {

    @Bean
    DynamicPropertyRegistrar unreachableAiServiceProperties() {
        String unreachableUrl = "http://127.0.0.1:" + AiServiceStub.closedPort();
        return registry -> registry.add("app.ai-service.base-url", () -> unreachableUrl);
    }
}
