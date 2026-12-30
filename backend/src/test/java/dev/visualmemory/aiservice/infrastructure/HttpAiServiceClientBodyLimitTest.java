package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpHandler;
import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceException;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.support.AiServiceStub;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.client.RestClient;

/** The response body is capped at 64 KiB, whether or not the server declares its length. */
class HttpAiServiceClientBodyLimitTest {

    private static final int LIMIT = BodyLimit.JSON.bytes();
    private static final byte[] UP_BODY =
            "{\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}}".getBytes(StandardCharsets.UTF_8);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    /** Far more than the buffers of both sides hold, and far less than a fast server sends in a second. */
    private static final long MANY_BYTES = 50_000_000;
    private static final String TOO_LARGE = "Invalid AI service response: body exceeds 64 KiB.";

    private final AiServiceStub stub = AiServiceStub.start();
    private HttpClient httpClient;

    @AfterEach
    void stopStubAndClient() {
        stub.close();
        if (httpClient != null) {
            httpClient.shutdownNow();
        }
    }

    private AiServiceClient client() {
        AiServiceProperties properties = new AiServiceProperties(stub.baseUrl(), TIMEOUT, TIMEOUT);
        httpClient = AiServiceClientConfiguration.httpClient(properties);
        return new HttpAiServiceClient(new AiServiceHttp(
                AiServiceClientConfiguration.aiServiceRestClient(RestClient.builder(), httpClient, properties)));
    }

    /** Valid JSON preceded by whitespace, so the body has exactly the requested size. */
    private static byte[] paddedBody(int size) {
        byte[] body = new byte[size];
        Arrays.fill(body, (byte) ' ');
        System.arraycopy(UP_BODY, 0, body, size - UP_BODY.length, UP_BODY.length);
        return body;
    }

    private static HttpHandler chunked(byte[] body) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write(body);
            } catch (IOException clientClosedEarly) {
                // expected when the client stops reading at the limit
            }
            exchange.close();
        };
    }

    /** Declares a body of this length and closes the connection without sending any of it. */
    private static HttpHandler declaredButNeverSent(int declaredLength) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, declaredLength);
            exchange.close();
        };
    }

    /** Sends the start of a chunked body and never ends it, as an endless body would. */
    private static HttpHandler chunkedAndNeverEnded(byte[] start) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(start);
            exchange.getResponseBody().flush();
        };
    }

    @Test
    void acceptsABodyOfExactlyTheLimit() {
        stub.on("/health/ready", AiServiceStub.json(200, new String(paddedBody(LIMIT), StandardCharsets.UTF_8)));

        assertThat(client().checkReadiness().isReady()).isTrue();
    }

    /** No byte of the body arrives: a client that needed the body would report a broken connection. */
    @Test
    void rejectsADeclaredLengthAboveTheLimitFromTheHeaderAlone() {
        stub.on("/health/ready", declaredButNeverSent(LIMIT + 1));

        assertThatThrownBy(client()::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage(TOO_LARGE);
    }

    @Test
    void rejectsAnUndeclaredLengthAboveTheLimit() {
        stub.on("/health/ready", chunked(paddedBody(LIMIT + 1)));

        assertThatThrownBy(client()::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage(TOO_LARGE);
    }

    /** The body never ends: a client that read to its end would end in the read timeout. */
    @Test
    void stopsReadingAtTheLimitWithoutWaitingForTheEndOfTheBody() {
        stub.on("/health/ready", chunkedAndNeverEnded(paddedBody(LIMIT + 1)));

        assertThatThrownBy(client()::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage(TOO_LARGE);
    }

    /**
     * Such an answer is refused before its body is needed. Spring reads a body that nobody has read
     * to its end when it closes the answer: without an end, until the read timeout, and as fast as
     * the server can send.
     */
    @ParameterizedTest(name = "HTTP {0}, {1}")
    @CsvSource({"200, text/html", "500, text/html", "503, text/html", "404, application/json"})
    void neverReadsTheEndlessBodyOfARefusedAnswer(int status, String contentType) {
        AtomicLong sentBytes = new AtomicLong();
        stub.on("/health/ready", endless(status, contentType, sentBytes));
        AiServiceClient client = client();

        long started = System.nanoTime();
        assertThatThrownBy(client::checkReadiness).isInstanceOf(AiServiceException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(TIMEOUT.dividedBy(2));
        assertThat(sentBytes.get()).isLessThan(MANY_BYTES);
    }

    private static HttpHandler endless(int status, String contentType, AtomicLong sentBytes) {
        return exchange -> {
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, 0);
            byte[] piece = new byte[LIMIT];
            try {
                while (true) {
                    exchange.getResponseBody().write(piece);
                    sentBytes.addAndGet(piece.length);
                }
            } catch (IOException clientClosedEarly) {
                exchange.close();
            }
        };
    }
}
