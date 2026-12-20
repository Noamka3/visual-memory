package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

class TransportFailureTypeTest {

    @Test
    void reportsTheOutermostIoFailure() {
        HttpConnectTimeoutException timeout = new HttpConnectTimeoutException("connect timed out");
        timeout.initCause(new ConnectException("connect timed out"));

        String type = HttpAiServiceClient.transportFailureType(new ResourceAccessException("I/O error", timeout));

        assertThat(type).isEqualTo("HttpConnectTimeoutException");
    }

    @Test
    void fallsBackToTheFailureItselfWithoutIoCause() {
        assertThat(HttpAiServiceClient.transportFailureType(new RestClientException("other")))
                .isEqualTo("RestClientException");
    }

    @Test
    void terminatesOnACyclicCauseChain() {
        RuntimeException first = new RuntimeException("first");
        RuntimeException second = new RuntimeException("second", first);
        first.initCause(second); // first -> second -> first -> ...

        String type = assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> HttpAiServiceClient.transportFailureType(first));

        assertThat(type).isEqualTo("RuntimeException");
    }
}
