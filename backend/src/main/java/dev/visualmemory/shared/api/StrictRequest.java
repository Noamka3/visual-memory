package dev.visualmemory.shared.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/** Checks that every API endpoint makes on its address, stricter than the framework's own. */
public final class StrictRequest {

    /** {@link UUID#fromString} alone also accepts shortened forms such as {@code 1-1-1-1-1}. */
    private static final Pattern CANONICAL_UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private StrictRequest() {
    }

    /** The id, or nothing if the text is missing or is not a UUID in its full form. */
    public static Optional<UUID> uuid(String text) {
        if (text == null || !CANONICAL_UUID.matcher(text).matches()) {
            return Optional.empty();
        }
        return Optional.of(UUID.fromString(text));
    }

    /** True for a path such as {@code /videos;x=1}: Spring ignores the part after the semicolon. */
    public static boolean hasPathParameters(HttpServletRequest request) {
        return request.getRequestURI().indexOf(';') >= 0;
    }
}
