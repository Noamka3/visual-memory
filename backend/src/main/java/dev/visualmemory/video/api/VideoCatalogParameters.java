package dev.visualmemory.video.api;

import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_FOLDER_ID;
import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_PAGINATION;
import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_TITLE;
import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_TITLE_SEARCH;
import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_VIDEO_ID;
import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.UNEXPECTED_PARAMETER;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.shared.api.StrictRequest;
import dev.visualmemory.video.api.InvalidCatalogRequestException.Reason;
import dev.visualmemory.video.application.VideoPageRequest;
import dev.visualmemory.video.domain.TitleSearch;
import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoTitle;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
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
 * rejected, and so is a parameter given twice. Only the value of {@code title}, which is free text,
 * is decoded.
 */
final class VideoCatalogParameters {

    private static final String PAGE = "page";
    private static final String SIZE = "size";
    private static final String FOLDER = "folder";
    private static final String TITLE = "title";
    private static final char REPLACEMENT_CHARACTER = '\uFFFD';
    /** The value of {@code folder} that asks for the videos in no folder. */
    private static final String NO_FOLDER = "none";
    /** ASCII digits only; nine digits always fit in an {@code int}, so parsing cannot overflow. */
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,9}");

    private VideoCatalogParameters() {
    }

    /** {@code page}, {@code size}, {@code folder} and {@code title}, each optional and given at most once; nothing else. */
    static VideoPageRequest pageRequest(HttpServletRequest request) {
        requireNoPathParameters(request);
        Integer page = null;
        Integer size = null;
        VideoFilter place = null;
        TitleSearch title = null;
        for (String parameter : parameters(request.getQueryString())) {
            int separator = parameter.indexOf('=');
            String name = separator < 0 ? parameter : parameter.substring(0, separator);
            String value = separator < 0 ? "" : parameter.substring(separator + 1);
            switch (name) {
                case PAGE -> page = onlyOnce(page, number(value), INVALID_PAGINATION);
                case SIZE -> size = onlyOnce(size, number(value), INVALID_PAGINATION);
                case FOLDER -> place = onlyOnce(place, placeFilter(value), INVALID_FOLDER_ID);
                case TITLE -> title = onlyOnce(title, titleSearch(value), INVALID_TITLE_SEARCH);
                default -> throw new InvalidCatalogRequestException(UNEXPECTED_PARAMETER);
            }
        }
        int requestedPage = page == null ? VideoPageRequest.DEFAULT_PAGE : page;
        int requestedSize = size == null ? VideoPageRequest.DEFAULT_SIZE : size;
        if (!VideoPageRequest.isWithinLimits(requestedPage, requestedSize)) {
            throw new InvalidCatalogRequestException(INVALID_PAGINATION);
        }
        VideoFilter requestedPlace = place == null ? VideoFilter.all() : place;
        return new VideoPageRequest(requestedPage, requestedSize, requestedPlace.withTitleContaining(title));
    }

    /** The id from the path, in canonical UUID form (either letter case); no parameters at all. */
    static VideoId videoId(HttpServletRequest request, String id) {
        if (request.getQueryString() != null || StrictRequest.hasPathParameters(request)) {
            throw new InvalidCatalogRequestException(UNEXPECTED_PARAMETER);
        }
        return StrictRequest.uuid(id)
                .map(VideoId::new)
                .orElseThrow(() -> new InvalidCatalogRequestException(INVALID_VIDEO_ID));
    }

    static FolderId folderId(String text) {
        return StrictRequest.uuid(text)
                .map(FolderId::new)
                .orElseThrow(() -> new InvalidCatalogRequestException(INVALID_FOLDER_ID));
    }

    static VideoTitle title(String text) {
        if (text == null) {
            throw new InvalidCatalogRequestException(INVALID_TITLE);
        }
        try {
            return new VideoTitle(text);
        } catch (IllegalArgumentException invalidTitle) {
            throw new InvalidCatalogRequestException(INVALID_TITLE);
        }
    }

    private static VideoFilter placeFilter(String value) {
        return value.equals(NO_FOLDER) ? VideoFilter.inNoFolder() : VideoFilter.in(folderId(value));
    }

    /**
     * The only value that may be percent-encoded, because it is free text. The decoder puts U+FFFD in
     * place of bytes that are not UTF-8, so a text that contains it is rejected.
     */
    private static TitleSearch titleSearch(String value) {
        try {
            String text = URLDecoder.decode(value, StandardCharsets.UTF_8);
            if (text.indexOf(REPLACEMENT_CHARACTER) >= 0) {
                throw new InvalidCatalogRequestException(INVALID_TITLE_SEARCH);
            }
            return new TitleSearch(text);
        } catch (IllegalArgumentException ex) {
            // Broken percent-encoding, or a text that breaks the rules of TitleSearch.
            throw new InvalidCatalogRequestException(INVALID_TITLE_SEARCH);
        }
    }

    /** No query string, or an empty one after {@code ?}, means no parameters. */
    private static String[] parameters(String queryString) {
        if (queryString == null || queryString.isEmpty()) {
            return new String[0];
        }
        // -1 keeps empty elements ("?page=1&", "?&"): their name is empty, so they are rejected.
        return queryString.split("&", -1);
    }

    private static int number(String value) {
        if (!NUMBER.matcher(value).matches()) {
            throw new InvalidCatalogRequestException(INVALID_PAGINATION);
        }
        return Integer.parseInt(value);
    }

    private static <T> T onlyOnce(T found, T value, Reason reasonIfRepeated) {
        if (found != null) {
            throw new InvalidCatalogRequestException(reasonIfRepeated);
        }
        return value;
    }

    private static void requireNoPathParameters(HttpServletRequest request) {
        if (StrictRequest.hasPathParameters(request)) {
            throw new InvalidCatalogRequestException(UNEXPECTED_PARAMETER);
        }
    }
}
