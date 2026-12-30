package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

/**
 * Lazy initialization creates a part of the application only when something asks for it. The check must
 * be there for the very first request all the same.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.main.lazy-initialization=true")
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class AllowedHostLazyStartTest {

    @LocalServerPort
    private int port;

    @Test
    void theFirstRequestIsAlreadyChecked() throws IOException {
        assertThat(statusLineFor("attacker.example")).startsWith("HTTP/1.1 400");
        assertThat(statusLineFor("localhost")).startsWith("HTTP/1.1 200");
    }

    private String statusLineFor(String host) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            String request = "GET /api/v1/videos HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return answer.lines().findFirst().orElse("");
        }
    }
}
