package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * One answer of the ai-service. It is untrusted: its body can only be reached through methods that
 * check the content type and the size first, and no text of the answer becomes part of a failure.
 *
 * <p>A body is read in two separate phases, so failures are classified by where they happen rather
 * than by exception type:
 *
 * <ol>
 *   <li><b>Transport:</b> the body is read into memory, up to its {@link BodyLimit}. An I/O failure
 *       here (reset, early close, read timeout) means the service is unavailable.</li>
 *   <li><b>Parsing:</b> the complete bytes are decoded. Any failure here (bad JSON, bad encoding,
 *       wrong shape, unknown enum value) means the response is invalid. No I/O happens in this
 *       phase, so an encoding error can never be mistaken for a transport problem.</li>
 * </ol>
 */
final class AiServiceResponse {

    /**
     * Not the application-wide mapper, so the ai-service contract does not change with unrelated JSON
     * settings. And stricter than Jackson's default, which takes a number for the position of an enum
     * value, {@code "true"} for true, 1.9 for 1, and the last of two members with the same name.
     */
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private final HttpStatusCode status;
    private final HttpHeaders headers;
    private final InputStream body;

    AiServiceResponse(HttpStatusCode status, HttpHeaders headers, InputStream body) {
        this.status = status;
        this.headers = headers;
        this.body = body;
    }

    HttpStatusCode status() {
        return status;
    }

    boolean hasStatus(HttpStatus expected) {
        return status.isSameCodeAs(expected);
    }

    void requireStatus(HttpStatus... expected) {
        if (Arrays.stream(expected).anyMatch(this::hasStatus)) {
            return;
        }
        if (status.is5xxServerError()) {
            throw new AiServiceUnavailableException("AI service returned HTTP " + status.value() + ".");
        }
        throw invalid("unexpected HTTP " + status.value());
    }

    <T> T readJson(Class<T> type) {
        return decode(read(MediaType.APPLICATION_JSON, "JSON", BodyLimit.JSON), type);
    }

    /** The code of an error answer (RFC 9457 problem details), or {@code null} if it has none. */
    String readProblemCode() {
        byte[] problem = read(MediaType.APPLICATION_PROBLEM_JSON, "problem JSON", BodyLimit.JSON);
        AiServiceProblem decoded = decode(problem, AiServiceProblem.class);
        return decoded == null ? null : decoded.code();
    }

    byte[] readJpeg() {
        byte[] jpeg = read(MediaType.IMAGE_JPEG, "JPEG", BodyLimit.THUMBNAIL);
        if (!JpegSignature.matches(jpeg)) {
            throw invalid("the picture does not begin and end like a JPEG");
        }
        return jpeg;
    }

    private byte[] read(MediaType expectedType, String typeName, BodyLimit limit) {
        requireContentType(expectedType, typeName);
        if (headers.getContentLength() > limit.bytes()) {
            throw tooLarge(limit);
        }
        try {
            // One byte more than allowed is enough to notice a body that is too large.
            byte[] bytes = body.readNBytes(limit.bytes() + 1);
            if (bytes.length > limit.bytes()) {
                throw tooLarge(limit);
            }
            return bytes;
        } catch (IOException ex) {
            throw new AiServiceUnavailableException(
                    "AI service connection failed while reading the response (" + ex.getClass().getSimpleName() + ").");
        }
    }

    /**
     * A server error without the expected content (e.g. an error page from a proxy in front of the
     * service) carries no contract: it means the service is unavailable. Any other content of the
     * wrong type breaks the contract.
     */
    private void requireContentType(MediaType expected, String typeName) {
        if (expected.equalsTypeAndSubtype(headers.getContentType())) {
            return;
        }
        if (status.is5xxServerError()) {
            throw new AiServiceUnavailableException(
                    "AI service returned HTTP " + status.value() + " without a " + typeName + " body.");
        }
        throw invalid("content type is not " + typeName);
    }

    private <T> T decode(byte[] json, Class<T> type) {
        try {
            return JSON_MAPPER.readValue(json, type);
        } catch (JacksonException ex) {
            throw invalid("unreadable body (" + ex.getClass().getSimpleName() + ")");
        }
    }

    private static AiServiceInvalidResponseException tooLarge(BodyLimit limit) {
        return invalid("body exceeds " + limit);
    }

    private static AiServiceInvalidResponseException invalid(String problem) {
        return new AiServiceInvalidResponseException("Invalid AI service response: " + problem + ".");
    }

    /** The only member of an error answer that is used. */
    private record AiServiceProblem(String code) {
    }
}
