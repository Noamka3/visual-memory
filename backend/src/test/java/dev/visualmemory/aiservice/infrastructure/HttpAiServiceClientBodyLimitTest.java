package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpHandler;
import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.support.AiServiceStub;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** The response body is capped at 64 KiB, whether or not the server declares its length. */
class HttpAiServiceClientBodyLimitTest {

    private static final int LIMIT = BoundedJsonBodyReader.MAX_BODY_BYTES;
    private static final byte[] UP_BODY =
            "{\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}}".getBytes(StandardCharsets.UTF_8);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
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
        return new HttpAiServiceClient(
                AiServiceClientConfiguration.aiServiceRestClient(RestClient.builder(), httpClient, properties),
                JsonMapper.shared());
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
            } catch (java.io.IOException clientClosedEarly) {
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
}
