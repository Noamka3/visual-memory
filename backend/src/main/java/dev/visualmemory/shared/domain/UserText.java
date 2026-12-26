package dev.visualmemory.shared.domain;

import java.util.Objects;

/**
 * The rules for a short text that a user gives something as its name: valid Unicode, no control
 * characters, a limited length after trimming spaces, and at least one visible character.
 *
 * <p>They match the CHECK constraints of the {@code core} schema:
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
 *   <li>At least one visible character is required, so a text made only of no-break or zero-width
 *       spaces, which the database would store as an apparently blank one, is rejected.</li>
 * </ul>
 */
public final class UserText {

    private UserText() {
    }

    /**
     * Returns {@code text} without the spaces around it, or throws an
     * {@link IllegalArgumentException} that calls it {@code what} and never quotes it.
     */
    public static String requireValid(String what, String text, int maxLength) {
        Objects.requireNonNull(text, what + " is required");
        if (text.codePoints().anyMatch(UserText::isUnpairedSurrogate)) {
            throw new IllegalArgumentException(what + " must be valid Unicode text");
        }
        if (text.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(what + " must not contain control characters");
        }
        String trimmed = trimSpaces(text);
        int length = trimmed.codePointCount(0, trimmed.length());
        if (length < 1 || length > maxLength) {
            throw new IllegalArgumentException(what + " must be 1 to " + maxLength + " characters after trimming");
        }
        if (trimmed.codePoints().allMatch(UserText::isInvisible)) {
            throw new IllegalArgumentException(what + " must contain a visible character");
        }
        return trimmed;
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
