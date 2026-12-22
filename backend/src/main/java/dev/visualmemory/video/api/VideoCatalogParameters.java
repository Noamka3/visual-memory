package dev.visualmemory.video.api;

import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_PAGINATION;
import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_VIDEO_ID;
import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.UNEXPECTED_PARAMETER;

import dev.visualmemory.video.application.VideoPageRequest;
import dev.visualmemory.video.domain.VideoId;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Reads the catalog endpoints' input strictly: what is not exactly the expected form is rejected,
 * never corrected or ignored.
 *
 * <p>Paging is read from the raw query string, not from the container's parsed parameters. The
 * container decodes names and values, keeps only what it could decode and offers the first of
 * several values, so a mistyped or repeated parameter would silently fall back to a default.
 * Here a parameter is accepted only as the literal text {@code page=<digits>} or
 * {@code size=<digits>}: a percent-encoded name or value, a sign, a space or an empty value is
 * rejected, and so is a parameter given twice.
 */
final class VideoCatalogParameters {

    private static final String PAGE = "page";
    private static final String SIZE = "size";
    /** ASCII digits only; nine digits always fit in an {@code int}, so parsing cannot overflow. */
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,9}");
    /** The canonical 8-4-4-4-12 form. {@link UUID#fromString} alone also accepts shorter groups. */
    private static final Pattern CANONICAL_UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private VideoCatalogParameters() {
    }

    /** {@code page} and {@code size}, each optional and given at most once; nothing else. */
    static VideoPageRequest pageRequest(HttpServletRequest request) {
        requireNoPathParameters(request);
        Integer page = null;
        Integer size = null;
        for (String parameter : parameters(request.getQueryString())) {
            int separator = parameter.indexOf('=');
            String name = separator < 0 ? parameter : parameter.substring(0, separator);
            if (name.equals(PAGE)) {
                page = onlyOnce(page, number(parameter, separator));
            } else if (name.equals(SIZE)) {
                size = onlyOnce(size, number(parameter, separator));
            } else {
                throw new InvalidCatalogRequestException(UNEXPECTED_PARAMETER);
            }
        }
        int requestedPage = page == null ? VideoPageRequest.DEFAULT_PAGE : page;
        int requestedSize = size == null ? VideoPageRequest.DEFAULT_SIZE : size;
        if (!VideoPageRequest.isWithinLimits(requestedPage, requestedSize)) {
            throw new InvalidCatalogRequestException(INVALID_PAGINATION);
        }
        return new VideoPageRequest(requestedPage, requestedSize);
    }

    /** The id from the path, in canonical UUID form (either letter case); no parameters at all. */
    static VideoId videoId(HttpServletRequest request, String id) {
        if (request.getQueryString() != null || hasPathParameters(request)) {
            throw new InvalidCatalogRequestException(UNEXPECTED_PARAMETER);
        }
        if (id == null || !CANONICAL_UUID.matcher(id).matches()) {
            throw new InvalidCatalogRequestException(INVALID_VIDEO_ID);
        }
        return new VideoId(UUID.fromString(id));
    }

    /** No query string, or an empty one after {@code ?}, means no parameters. */
    private static String[] parameters(String queryString) {
        if (queryString == null || queryString.isEmpty()) {
            return new String[0];
        }
        return queryString.split("&", -1);
    }

    private static int number(String parameter, int separator) {
        String value = separator < 0 ? "" : parameter.substring(separator + 1);
        if (!NUMBER.matcher(value).matches()) {
            throw new InvalidCatalogRequestException(INVALID_PAGINATION);
        }
        return Integer.parseInt(value);
    }

    private static Integer onlyOnce(Integer found, int value) {
        if (found != null) {
            throw new InvalidCatalogRequestException(INVALID_PAGINATION);
        }
        return value;
    }

    private static void requireNoPathParameters(HttpServletRequest request) {
        if (hasPathParameters(request)) {
            throw new InvalidCatalogRequestException(UNEXPECTED_PARAMETER);
        }
    }

    /** {@code /api/v1/videos;name=value}: Spring ignores the part after ';' when matching the route. */
    private static boolean hasPathParameters(HttpServletRequest request) {
        return request.getRequestURI().indexOf(';') >= 0;
    }
}
