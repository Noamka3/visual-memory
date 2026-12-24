package dev.visualmemory.video.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VideoTitleTest {

    @ParameterizedTest
    @ValueSource(strings = {"A", "My holiday video", "כותרת בעברית", "  spaces around are kept  "})
    void acceptsValidTitlesAndKeepsThemAsGiven(String title) {
        assertThat(new VideoTitle(title).value()).isEqualTo(title);
    }

    @Test
    void acceptsExactlyTheMaximumLength() {
        assertThat(new VideoTitle("x".repeat(VideoTitle.MAX_LENGTH)).value()).hasSize(200);
    }

    @Test
    void countsCodePointsNotUtf16Units() {
        // 200 emoji are 400 UTF-16 units but 200 characters, as PostgreSQL's char_length counts them.
        String emoji = "\uD83C\uDFAC".repeat(VideoTitle.MAX_LENGTH);

        assertThat(new VideoTitle(emoji).value()).isEqualTo(emoji);
        assertThatIllegalArgumentException().isThrownBy(() -> new VideoTitle(emoji + "\uD83C\uDFAC"));
    }

    @Test
    void measuresLengthAfterTrimmingSpaces() {
        String padded = "   " + "x".repeat(VideoTitle.MAX_LENGTH) + "   ";
        assertThat(new VideoTitle(padded).value()).isEqualTo(padded);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "     "})
    void rejectsEmptyOrSpacesOnly(String title) {
        assertThatIllegalArgumentException().isThrownBy(() -> new VideoTitle(title))
                .withMessageContaining("1 to 200");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u00A0", "\u00A0\u00A0", "\u200B", "\u2003", " \u00A0 ", "\u3000", "\uFEFF"})
    void rejectsTitlesWithoutAVisibleCharacter(String title) {
        assertThatIllegalArgumentException().isThrownBy(() -> new VideoTitle(title))
                .withMessage("title must contain a visible character");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u00A0A\u00A0", "A\u200BB", "\uD83C\uDFAC"})
    void acceptsTitlesWithAVisibleCharacterAmongInvisibleOnes(String title) {
        assertThat(new VideoTitle(title).value()).isEqualTo(title);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\uD800b", "\uDC00", "x\uD83C"})
    void rejectsUnpairedSurrogates(String title) {
        assertThatIllegalArgumentException().isThrownBy(() -> new VideoTitle(title))
                .withMessage("title must be valid Unicode text");
    }

    /** A title is user text; printing a domain object must not put it into a log line. */
    @Test
    void toStringNeverShowsTheTitle() {
        assertThat(new VideoTitle("A video")).hasToString("VideoTitle[hidden]");
    }

    @Test
    void rejectsTitlesOverTheMaximumLength() {
        assertThatIllegalArgumentException().isThrownBy(() -> new VideoTitle("x".repeat(201)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"line\nbreak", "tab\there", "carriage\rreturn", "nul\u0000", "delete\u007F", "c1\u0085"})
    void rejectsControlCharacters(String title) {
        assertThatIllegalArgumentException().isThrownBy(() -> new VideoTitle(title))
                .withMessageContaining("control characters");
    }

    @Test
    void errorMessagesDoNotEchoTheTitle() {
        String title = "secret-looking\ttitle";
        assertThatIllegalArgumentException().isThrownBy(() -> new VideoTitle(title))
                .withMessageNotContaining("secret-looking");
    }

    @Test
    void rejectsNull() {
        assertThatNullPointerException().isThrownBy(() -> new VideoTitle(null));
    }
}
