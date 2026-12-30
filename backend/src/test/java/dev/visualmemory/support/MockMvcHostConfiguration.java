package dev.visualmemory.support;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcBuilderCustomizer;
import org.springframework.context.annotation.Bean;

/**
 * Gives every request of MockMvc a {@code Host}, as every real client does. MockMvc sends none by itself,
 * and the backend refuses such a request ({@code AllowedHostFilter}).
 */
@TestConfiguration(proxyBeanMethods = false)
public class MockMvcHostConfiguration {

    @Bean
    MockMvcBuilderCustomizer requestsNameThisComputer() {
        return builder -> builder.defaultRequest(get("/").header("Host", "localhost"));
    }
}
