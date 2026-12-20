package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.client.ClientHttpResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads a JSON response body in two separate phases, so failures are classified by where they
 * happen rather than by exception type:
 *
 * <ol>
 *   <li><b>Transport:</b> the body is read into memory, at most {@value #MAX_BODY_BYTES} bytes.
 *       An I/O failure here (reset, early close, read timeout) means the service is unavailable.</li>
 *   <li><b>Parsing:</b> the complete bytes are decoded. Any failure here (bad JSON, bad encoding,
 *       wrong shape, unknown enum value) means the response is invalid. No I/O happens in this
 *       phase, so an encoding error can never be mistaken for a transport problem.</li>
 * </ol>
 */
final class BoundedJsonBodyReader {

    static final int MAX_BODY_BYTES = 64 * 1024;

    private final JsonMapper jsonMapper;

    BoundedJsonBodyReader(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    <T> T read(ClientHttpResponse response, Class<T> type) {
        byte[] body = readBounded(response);
        try {
            return jsonMapper.readValue(body, type);
        } catch (JacksonException ex) {
            throw new AiServiceInvalidResponseException(
                    "Invalid AI service response: unreadable body (" + ex.getClass().getSimpleName() + ").");
        }
    }

    private static byte[] readBounded(ClientHttpResponse response) {
        if (response.getHeaders().getContentLength() > MAX_BODY_BYTES) {
            throw tooLarge();
        }
        try (InputStream in = response.getBody()) {
            byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw tooLarge();
            }
            return bytes;
        } catch (IOException ex) {
            throw new AiServiceUnavailableException(
                    "AI service connection failed while reading the response (" + ex.getClass().getSimpleName() + ").");
        }
    }

    private static AiServiceInvalidResponseException tooLarge() {
        return new AiServiceInvalidResponseException(
                "Invalid AI service response: body exceeds " + MAX_BODY_BYTES / 1024 + " KiB.");
    }
}
