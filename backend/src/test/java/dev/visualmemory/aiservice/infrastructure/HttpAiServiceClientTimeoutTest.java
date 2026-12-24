package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import dev.visualmemory.support.AiServiceStub;
import dev.visualmemory.support.LogEvents;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real HTTP over loopback through the production request factory (JDK HttpClient), proving
 * that the configured connect and read timeouts are enforced by the actual client.
 */
@ExtendWith(OutputCaptureExtension.class)
class HttpAiServiceClientTimeoutTest {

    private static final Duration SHORT_TIMEOUT = Duration.ofMillis(300);
    private static final Duration GENEROUS_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SERVER_DELAY = Duration.ofSeconds(3);
    private static final Duration UPPER_BOUND = Duration.ofMillis(1500);
    /** TEST-NET-1 (RFC 5737): reserved for documentation, never routed, so connects get no answer. */
    private static final String NON_ROUTABLE_HOST = "192.0.2.1";
    private static final int PROBE_TIMEOUT_MILLIS = 500;
    private static final String UP_BODY = "{\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}}";

    private static final List<HttpClient> HTTP_CLIENTS = new ArrayList<>();

    private final AiServiceStub stub = AiServiceStub.start();

    @AfterEach
    void stopStubAndClients() {
        stub.close();
        HTTP_CLIENTS.forEach(HttpClient::shutdownNow);
        HTTP_CLIENTS.clear();
    }

    private static AiServiceClient clientFor(String baseUrl, Duration connectTimeout, Duration readTimeout) {
        AiServiceProperties properties = new AiServiceProperties(baseUrl, connectTimeout, readTimeout);
        HttpClient httpClient = AiServiceClientConfiguration.httpClient(properties);
        HTTP_CLIENTS.add(httpClient);
        return new HttpAiServiceClient(
                AiServiceClientConfiguration.aiServiceRestClient(RestClient.builder(), httpClient, properties),
                JsonMapper.shared());
    }

    private static Duration timeToFailure(AiServiceClient client, Class<? extends Exception> expected, String rootCause) {
        long started = System.nanoTime();
        assertThatThrownBy(client::checkReadiness).isInstanceOf(expected).hasMessageContaining(rootCause);
        return Duration.ofNanos(System.nanoTime() - started);
    }

    @Test
    void completesARealRoundTrip() {
        stub.on("/health/ready", AiServiceStub.json(200, UP_BODY));

        assertThat(clientFor(stub.baseUrl(), GENEROUS_TIMEOUT, GENEROUS_TIMEOUT).checkReadiness().isReady()).isTrue();
    }

    @Test
    void enforcesTheReadTimeoutWhenHeadersAreSlow() {
        stub.on("/health/ready", exchange -> {
            sleep(SERVER_DELAY);
            AiServiceStub.json(200, UP_BODY).handle(exchange);
        });

        Duration elapsed = timeToFailure(clientFor(stub.baseUrl(), GENEROUS_TIMEOUT, SHORT_TIMEOUT),
                AiServiceUnavailableException.class, "HttpTimeoutException");

        assertThat(elapsed).isBetween(SHORT_TIMEOUT.minusMillis(50), UPPER_BOUND);
    }

    @Test
    void enforcesTheReadTimeoutWhenTheBodyStalls() {
        stub.on("/health/ready", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, UP_BODY.length());
            exchange.getResponseBody().write(UP_BODY.substring(0, 10).getBytes());
            exchange.getResponseBody().flush();
            sleep(SERVER_DELAY);
            exchange.close();
        });

        Duration elapsed = timeToFailure(clientFor(stub.baseUrl(), GENEROUS_TIMEOUT, SHORT_TIMEOUT),
                AiServiceUnavailableException.class, "while reading the response");

        assertThat(elapsed).isBetween(SHORT_TIMEOUT.minusMillis(50), UPPER_BOUND);
    }

    @Test
    void readTimeoutIsADeadlineEvenWhileTheBodyKeepsTrickling() {
        stub.on("/health/ready", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0); // chunked
            for (int i = 0; i < 30; i++) { // one byte every 100 ms for 3 s: never idle for long
                exchange.getResponseBody().write(' ');
                exchange.getResponseBody().flush();
                sleep(Duration.ofMillis(100));
            }
            exchange.close();
        });

        Duration elapsed = timeToFailure(clientFor(stub.baseUrl(), GENEROUS_TIMEOUT, SHORT_TIMEOUT),
                AiServiceUnavailableException.class, "while reading the response");

        assertThat(elapsed).isBetween(SHORT_TIMEOUT.minusMillis(50), UPPER_BOUND);
    }

    @Test
    void reportsABodyCutShortByTheServerAsUnavailable() {
        stub.on("/health/ready", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, UP_BODY.length());
            exchange.getResponseBody().write(UP_BODY.substring(0, 10).getBytes());
            exchange.close();
        });

        timeToFailure(clientFor(stub.baseUrl(), GENEROUS_TIMEOUT, GENEROUS_TIMEOUT),
                AiServiceUnavailableException.class, "while reading the response");
    }

    /**
     * Opt-in ({@code ./mvnw test -Dtests.network=true}): needs a network that silently drops
     * packets to TEST-NET-1. The default suite checks the connect timeout wiring
     * deterministically in {@link AiServiceClientConfigurationTest}.
     */
    @Test
    @Tag("network")
    @EnabledIfSystemProperty(named = "tests.network", matches = "true")
    void enforcesTheConnectTimeoutWhenTheHostDoesNotAnswer() {
        assertThat(connectAttemptsHang())
                .as("this network must silently drop packets to %s; it rejects them instead", NON_ROUTABLE_HOST)
                .isTrue();

        Duration elapsed = timeToFailure(clientFor("http://" + NON_ROUTABLE_HOST + ":80", SHORT_TIMEOUT, GENEROUS_TIMEOUT),
                AiServiceUnavailableException.class, "HttpConnectTimeoutException");

        assertThat(elapsed).isBetween(SHORT_TIMEOUT.minusMillis(50), UPPER_BOUND);
    }

    /** The failure's text and its one log line are fixed: neither holds the service's address. */
    @Test
    void failsFastWhenTheConnectionIsRefused(CapturedOutput output) {
        int closedPort = AiServiceStub.closedPort();
        AiServiceClient client = clientFor("http://127.0.0.1:" + closedPort, GENEROUS_TIMEOUT, GENEROUS_TIMEOUT);

        long started = System.nanoTime();
        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceUnavailableException.class)
                .hasMessage("AI service unreachable (ConnectException).")
                .hasNoCause();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(UPPER_BOUND);

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.from(HttpAiServiceClient.class)).singleElement().satisfies(event -> {
            assertThat(event.level()).isEqualTo("WARN");
            assertThat(event.message())
                    .isEqualTo("AI service call /health/ready failed: AI service unreachable (ConnectException).");
        });
        assertThat(logs.text()).as("the service's address").doesNotContain("127.0.0.1").doesNotContain(":" + closedPort);
    }

    @Test
    void doesNotFollowRedirects() {
        stub.on("/health/ready", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://example.com/health/ready");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        assertThatThrownBy(clientFor(stub.baseUrl(), GENEROUS_TIMEOUT, GENEROUS_TIMEOUT)::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageContaining("unexpected HTTP 302");
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /** True when a raw connection attempt gets no answer at all (the packets are silently dropped). */
    private static boolean connectAttemptsHang() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(NON_ROUTABLE_HOST, 80), PROBE_TIMEOUT_MILLIS);
            return false;
        } catch (SocketTimeoutException ex) {
            return true;
        } catch (IOException ex) {
            return false;
        }
    }
}
