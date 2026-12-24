package dev.visualmemory.video.domain;

import java.util.Objects;

/**
 * A video title: valid Unicode text of 1 to 200 characters after trimming spaces, with no
 * control characters and at least one visible character.
 *
 * <p>Matches {@code videos_title_check}:
 * <ul>
 *   <li>Lengths count Unicode code points, as PostgreSQL's {@code char_length} does, and only the
 *       space character is trimmed, as {@code btrim} does.</li>
 *   <li>Control characters ({@link Character#isISOControl}: U+0000–U+001F and U+007F–U+009F) are
 *       the ones {@code [[:cntrl:]]} matches in the database's {@code en_US.utf8} locale. This
 *       depends on the locale; {@code CoreSchemaMigrationTest} pins it.</li>
 * </ul>
 *
 * <p>Two rules are the domain's own:
 * <ul>
 *   <li>Unpaired surrogates are rejected: the PostgreSQL driver would silently store them as
 *       {@code ?}.</li>
 *   <li>At least one visible character is required, so a title made only of no-break or
 *       zero-width spaces, which the database would store as an apparently blank title, is
 *       rejected.</li>
 * </ul>
 *
 * <p>The title is stored as given; trimming is used only to measure it.
 */
public record VideoTitle(String value) {

    public static final int MAX_LENGTH = 200;

    public VideoTitle {
        Objects.requireNonNull(value, "title is required");
        if (value.codePoints().anyMatch(VideoTitle::isUnpairedSurrogate)) {
            throw new IllegalArgumentException("title must be valid Unicode text");
        }
        if (value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("title must not contain control characters");
        }
        String trimmed = trimSpaces(value);
        int length = trimmed.codePointCount(0, trimmed.length());
        if (length < 1 || length > MAX_LENGTH) {
            throw new IllegalArgumentException("title must be 1 to " + MAX_LENGTH + " characters after trimming");
        }
        if (trimmed.codePoints().allMatch(VideoTitle::isInvisible)) {
            throw new IllegalArgumentException("title must contain a visible character");
        }
    }

    /** Never shows the title: it is user text, and printing a domain object must not put it into a log line. */
    @Override
    public String toString() {
        return "VideoTitle[hidden]";
    }

    /** {@link String#codePoints} yields an unpaired surrogate as a code point of its own. */
    private static boolean isUnpairedSurrogate(int codePoint) {
        return Character.getType(codePoint) == Character.SURROGATE;
    }

    /** Whitespace of any kind, or a format character such as a zero-width space. */
    private static boolean isInvisible(int codePoint) {
        return Character.isWhitespace(codePoint)
                || Character.isSpaceChar(codePoint)
                || Character.getType(codePoint) == Character.FORMAT;
    }

    private static String trimSpaces(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == ' ') {
            start++;
        }
        while (end > start && text.charAt(end - 1) == ' ') {
            end--;
        }
        return text.substring(start, end);
    }
}
