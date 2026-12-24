package dev.visualmemory.video.api;

import static dev.visualmemory.video.api.InvalidCatalogRequestException.Reason.INVALID_RANGE;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;

/**
 * The byte ranges a GET request asks for, read as RFC 9110 section 14 defines them, and the
 * decision which part of a file to send.
 *
 * <p>Reading the header ({@link #of}) needs no file:
 * <ul>
 *   <li>no {@code Range} header, or an {@code If-Range} header: the whole file. No validator
 *       (ETag, Last-Modified) is issued, so an {@code If-Range} condition can never be confirmed,
 *       and a range must then be ignored, not served unverified. The {@code Range} header is not
 *       even read in that case;</li>
 *   <li>a range unit other than {@code bytes} (compared without regard to case): ignored, the
 *       whole file;</li>
 *   <li>{@code bytes=} followed by anything but a list of {@code first-last}, {@code first-} and
 *       {@code -suffixLength}: malformed, {@code 400}. So are a last position before the first,
 *       a list of more than {@link #MAX_RANGES} elements, more than one {@code Range} header and a
 *       header longer than {@link #MAX_HEADER_LENGTH} characters.</li>
 * </ul>
 * Empty list elements ({@code bytes=0-1,,5-6}) are skipped, as HTTP requires of a recipient
 * (RFC 9110 section 5.6.1.2); a list with nothing else in it is malformed. Every range is validated
 * before any decision is made. Positions of any length are accepted and compared exactly: one too
 * large for a {@code long} then counts as the largest {@code long}, which is past the end of any file.
 *
 * <p>Deciding ({@link #within}) needs the file's size: no range that selects a byte is
 * {@code 416}; exactly one range is served, cut at the end of the file; several ranges are
 * answered with the whole file, which HTTP allows (ARCHITECTURE §8.1).
 */
final class RequestedRange {

    static final int MAX_RANGES = 16;
    static final int MAX_HEADER_LENGTH = 512;

    private static final String BYTES = "bytes";
    /** An HTTP token: the form of a range unit. */
    private static final Pattern UNIT = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Pattern INT_RANGE = Pattern.compile("([0-9]+)-([0-9]*)");
    private static final Pattern SUFFIX_RANGE = Pattern.compile("-([0-9]+)");
    private static final BigInteger LARGEST_POSITION = BigInteger.valueOf(Long.MAX_VALUE);
    private static final long NO_END = -1;

    private static final RequestedRange WHOLE_FILE = new RequestedRange(List.of());

    private final List<Spec> specs;

    private RequestedRange(List<Spec> specs) {
        this.specs = specs;
    }

    /** A part of a file: {@code start} and {@code end} are both included. */
    record Part(long start, long end) {

        long length() {
            return end - start + 1;
        }
    }

    /** One element of the range list, in the two forms RFC 9110 defines. */
    private sealed interface Spec permits IntRange, SuffixRange {

        Optional<Part> within(long size);
    }

    /** {@code first-last}, or {@code first-} to the end of the file when {@code last} is {@link #NO_END}. */
    private record IntRange(long first, long last) implements Spec {

        @Override
        public Optional<Part> within(long size) {
            if (first >= size) {
                return Optional.empty();
            }
            return Optional.of(new Part(first, last == NO_END ? size - 1 : Math.min(last, size - 1)));
        }
    }

    /** {@code -length}: the last {@code length} bytes of the file. */
    private record SuffixRange(long length) implements Spec {

        @Override
        public Optional<Part> within(long size) {
            return length == 0 ? Optional.empty() : Optional.of(new Part(Math.max(0, size - length), size - 1));
        }
    }

    static RequestedRange of(HttpServletRequest request) {
        if (request.getHeader(HttpHeaders.IF_RANGE) != null) {
            return WHOLE_FILE;
        }
        List<String> headers = Collections.list(request.getHeaders(HttpHeaders.RANGE));
        if (headers.isEmpty()) {
            return WHOLE_FILE;
        }
        if (headers.size() > 1 || headers.get(0).length() > MAX_HEADER_LENGTH) {
            throw new InvalidCatalogRequestException(INVALID_RANGE);
        }
        String header = headers.get(0);
        int separator = header.indexOf('=');
        if (separator < 0 || !UNIT.matcher(header.substring(0, separator)).matches()) {
            throw new InvalidCatalogRequestException(INVALID_RANGE);
        }
        if (!header.substring(0, separator).equalsIgnoreCase(BYTES)) {
            return WHOLE_FILE;
        }
        return new RequestedRange(specs(header.substring(separator + 1)));
    }

    /**
     * The part of a file of {@code size} bytes to send, or empty for the whole file.
     *
     * @throws RangeNotSatisfiableException if ranges were given and none selects a byte
     */
    Optional<Part> within(long size) {
        if (specs.isEmpty()) {
            return Optional.empty();
        }
        List<Part> satisfiable = specs.stream().flatMap(spec -> spec.within(size).stream()).toList();
        if (satisfiable.isEmpty()) {
            throw new RangeNotSatisfiableException(size);
        }
        return specs.size() == 1 ? Optional.of(satisfiable.get(0)) : Optional.empty();
    }

    private static List<Spec> specs(String rangeSet) {
        String[] elements = rangeSet.split(",", -1);
        if (elements.length > MAX_RANGES) {
            throw new InvalidCatalogRequestException(INVALID_RANGE);
        }
        List<Spec> specs = new ArrayList<>(elements.length);
        for (String element : elements) {
            String range = withoutOptionalWhitespace(element);
            if (!range.isEmpty()) {
                specs.add(spec(range));
            }
        }
        if (specs.isEmpty()) {
            throw new InvalidCatalogRequestException(INVALID_RANGE);
        }
        return List.copyOf(specs);
    }

    private static Spec spec(String text) {
        Matcher intRange = INT_RANGE.matcher(text);
        if (intRange.matches()) {
            BigInteger first = new BigInteger(intRange.group(1));
            if (intRange.group(2).isEmpty()) {
                return new IntRange(position(first), NO_END);
            }
            BigInteger last = new BigInteger(intRange.group(2));
            if (last.compareTo(first) < 0) {
                throw new InvalidCatalogRequestException(INVALID_RANGE);
            }
            return new IntRange(position(first), position(last));
        }
        Matcher suffixRange = SUFFIX_RANGE.matcher(text);
        if (suffixRange.matches()) {
            return new SuffixRange(position(new BigInteger(suffixRange.group(1))));
        }
        throw new InvalidCatalogRequestException(INVALID_RANGE);
    }

    /** The header's length is limited, so these numbers are at most a few hundred digits long. */
    private static long position(BigInteger exact) {
        return exact.min(LARGEST_POSITION).longValueExact();
    }

    /** HTTP lists allow spaces and tabs around the commas, and nothing else. */
    private static String withoutOptionalWhitespace(String element) {
        int start = 0;
        int end = element.length();
        while (start < end && isOptionalWhitespace(element.charAt(start))) {
            start++;
        }
        while (end > start && isOptionalWhitespace(element.charAt(end - 1))) {
            end--;
        }
        return element.substring(start, end);
    }

    private static boolean isOptionalWhitespace(char character) {
        return character == ' ' || character == '\t';
    }
}
