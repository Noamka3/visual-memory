package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.VideoHeaders.REAL_MKV;
import static dev.visualmemory.video.application.VideoHeaders.REAL_MP4;
import static dev.visualmemory.video.application.VideoHeaders.REAL_WEBM;
import static dev.visualmemory.video.application.VideoHeaders.concat;
import static dev.visualmemory.video.application.VideoHeaders.hex;
import static dev.visualmemory.video.application.VideoUploadValidator.PREFIX_BYTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.application.VideoUploadRejectedException.Reason;
import dev.visualmemory.video.domain.VideoFormat;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class VideoUploadValidatorTest {

    private static final String TITLE = "Lecture 3";

    private final VideoUploadValidator validator = new VideoUploadValidator();

    @Nested
    class AcceptedUploads {

        @Test
        void acceptsAnMp4AndReturnsTheTitleAndFormat() throws IOException {
            ValidatedVideoUpload upload = validator.validate(TITLE, "video/mp4", stream(mp4(100)));

            assertThat(upload.title().value()).isEqualTo(TITLE);
            assertThat(upload.format()).isEqualTo(VideoFormat.MP4);
        }

        @Test
        void acceptsAWebm() {
            assertThat(validator.validate(TITLE, "video/webm", stream(webm(100))).format()).isEqualTo(VideoFormat.WEBM);
        }

        @ParameterizedTest
        @ValueSource(strings = {"Video/MP4", "VIDEO/MP4", " video/mp4 ", "\tvideo/mp4", "video/mp4; codecs=\"avc1.42E01E\"", "video/mp4;"})
        void ignoresLetterCaseSpacesAndParametersOfTheDeclaredType(String declared) {
            assertThat(validator.validate(TITLE, declared, stream(mp4(64))).format()).isEqualTo(VideoFormat.MP4);
        }

        @ParameterizedTest
        @ValueSource(ints = {32, 33, PREFIX_BYTES - 1, PREFIX_BYTES, PREFIX_BYTES + 1, 3 * PREFIX_BYTES + 7, 1_000_000})
        void theReturnedStreamHasEveryByteOfTheOriginalInOrder(int length) throws IOException {
            byte[] original = mp4(length);

            ValidatedVideoUpload upload = validator.validate(TITLE, "video/mp4", stream(original));

            assertThat(upload.content().readAllBytes()).isEqualTo(original);
        }

        @Test
        void partialReadsFromTheCallersStreamLoseNoBytes() throws IOException {
            byte[] original = webm(PREFIX_BYTES * 2 + 3);

            ValidatedVideoUpload upload = validator.validate(TITLE, "video/webm", new TricklingStream(original, 1));

            assertThat(upload.content().readAllBytes()).isEqualTo(original);
        }

        @Test
        void aSlowStreamShorterThanThePrefixLosesNoBytes() throws IOException {
            byte[] original = mp4(1000);

            ValidatedVideoUpload upload = validator.validate(TITLE, "video/mp4", new TricklingStream(original, 1));

            assertThat(upload.content().readAllBytes()).isEqualTo(original);
        }

        @Test
        void irregularReadSizesLoseNoBytes() throws IOException {
            byte[] original = mp4(PREFIX_BYTES * 3);

            ValidatedVideoUpload upload = validator.validate(TITLE, "video/mp4", new TricklingStream(original, 7));

            assertThat(readInSmallChunks(upload.content())).isEqualTo(original);
        }

        @Test
        void readsAtMostThePrefixBeforeReturning() {
            TrackingStream content = new TrackingStream(mp4(10 * PREFIX_BYTES));

            validator.validate(TITLE, "video/mp4", content);

            assertThat(content.bytesRead).isEqualTo(PREFIX_BYTES);
        }
    }

    @Nested
    class StreamOwnership {

        @Test
        void neverClosesTheCallersStreamEvenWhenReadToTheEnd() throws IOException {
            TrackingStream original = new TrackingStream(mp4(PREFIX_BYTES + 100));
            ValidatedVideoUpload upload = validator.validate(TITLE, "video/mp4", original);

            assertThat(upload.content().readAllBytes()).hasSize(PREFIX_BYTES + 100);
            assertThat(upload.content().read()).isEqualTo(-1);
            assertThat(original.closed).as("closed after reading to EOF").isFalse();
        }

        @Test
        void closingTheReturnedStreamDoesNotCloseTheCallersStream() throws IOException {
            TrackingStream original = new TrackingStream(mp4(PREFIX_BYTES + 100));
            ValidatedVideoUpload upload = validator.validate(TITLE, "video/mp4", original);

            upload.content().close();

            assertThat(original.closed).isFalse();
        }

        @Test
        void aRejectedUploadDoesNotCloseTheCallersStream() {
            TrackingStream original = new TrackingStream(hex("89504e470d0a1a0a00000000000000000000"));

            assertThatThrownBy(() -> validator.validate(TITLE, "video/mp4", original))
                    .isInstanceOf(VideoUploadRejectedException.class);
            assertThat(original.closed).isFalse();
        }
    }

    @Nested
    class Title {

        @Test
        void aMissingTitleIsRejectedBeforeAnyByteIsRead() {
            TrackingStream content = new TrackingStream(mp4(100));

            assertRejected(() -> validator.validate(null, "video/mp4", content), Reason.INVALID_TITLE, "title is required");
            assertThat(content.bytesRead).isZero();
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "   ", "\u200B\u00A0", "bad\u0007title"})
        void anInvalidTitleIsRejectedWithTheDomainMessageAndReadsNothing(String title) {
            TrackingStream content = new TrackingStream(mp4(100));

            assertThatThrownBy(() -> validator.validate(title, "video/mp4", content))
                    .isInstanceOfSatisfying(VideoUploadRejectedException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(Reason.INVALID_TITLE))
                    .hasMessageStartingWith("title must");
            assertThat(content.bytesRead).isZero();
        }

        @Test
        void theMessageNeverContainsTheSubmittedTitle() {
            String longTitle = "secret-title-" + "x".repeat(300);

            assertThatThrownBy(() -> validator.validate(longTitle, "video/mp4", stream(mp4(64))))
                    .hasMessage("title must be 1 to 200 characters after trimming")
                    .hasMessageNotContaining("secret-title");
        }
    }

    @Nested
    class DeclaredContentType {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   ", "video/quicktime", "video/x-matroska", "application/octet-stream",
            "text/html", "video/mp4x", "video/mp", "video", "video/ mp4", "image/png", "\u2003video/mp4"})
        void anUnsupportedTypeIsRejectedBeforeAnyByteIsRead(String declared) {
            TrackingStream content = new TrackingStream(mp4(64));

            assertRejected(() -> validator.validate(TITLE, declared, content),
                    Reason.UNSUPPORTED_CONTENT_TYPE, "content type must be video/mp4 or video/webm");
            assertThat(content.bytesRead).isZero();
        }

        @Test
        void theMessageNeverContainsTheSubmittedType() {
            assertThatThrownBy(() -> validator.validate(TITLE, "text/html; secret=injected", stream(mp4(64))))
                    .hasMessageNotContaining("injected")
                    .hasMessageNotContaining("text/html");
        }
    }

    @Nested
    class Content {

        @Test
        void emptyContentIsRejected() {
            assertRejected(() -> validator.validate(TITLE, "video/mp4", InputStream.nullInputStream()),
                    Reason.EMPTY_FILE, "video file is empty");
        }

        @ParameterizedTest
        @ValueSource(strings = {
            "89504e470d0a1a0a0000000d49484452",           // PNG declared as video/mp4
            "3c68746d6c3e3c7363726970743e3c2f7363726970743e", // <html><script></script>
            "00000014667479707174202000000200717420200000"     // QuickTime
        })
        void contentThatIsNotMp4OrWebmIsRejected(String header) {
            assertRejected(() -> validator.validate(TITLE, "video/mp4", stream(concat(hex(header), new byte[64]))),
                    Reason.UNRECOGNIZED_CONTENT, "content is not a recognized MP4 or WebM video");
        }

        @Test
        void matroskaDeclaredAsWebmIsRejected() {
            assertRejected(() -> validator.validate(TITLE, "video/webm", stream(concat(REAL_MKV, new byte[64]))),
                    Reason.UNRECOGNIZED_CONTENT, "content is not a recognized MP4 or WebM video");
        }

        @Test
        void aPartialSignatureIsRejected() {
            byte[] truncatedHeader = Arrays.copyOf(REAL_WEBM, 20);

            assertRejected(() -> validator.validate(TITLE, "video/webm", stream(truncatedHeader)),
                    Reason.UNRECOGNIZED_CONTENT, "content is not a recognized MP4 or WebM video");
        }

        @Test
        void webmDeclaredAsMp4IsAMismatch() {
            assertRejected(() -> validator.validate(TITLE, "video/mp4", stream(webm(100))),
                    Reason.CONTENT_TYPE_MISMATCH, "declared content type does not match the video content");
        }

        @Test
        void mp4DeclaredAsWebmIsAMismatch() {
            assertRejected(() -> validator.validate(TITLE, "video/webm", stream(mp4(100))),
                    Reason.CONTENT_TYPE_MISMATCH, "declared content type does not match the video content");
        }

        @Test
        void aReadFailureInThePrefixIsAContentReadFailure() {
            IOException broken = new IOException("connection reset");

            assertThatThrownBy(() -> validator.validate(TITLE, "video/mp4", new FailingStream(mp4(10), broken)))
                    .isExactlyInstanceOf(VideoContentReadException.class)
                    .hasMessage("could not read the video content")
                    .hasCause(broken);
        }

        @Test
        void aReadFailureAfterThePrefixSurfacesWhenTheContentIsRead() throws IOException {
            IOException broken = new IOException("connection reset");
            ValidatedVideoUpload upload =
                    validator.validate(TITLE, "video/mp4", new FailingStream(mp4(PREFIX_BYTES + 10), broken));

            assertThatThrownBy(() -> upload.content().readAllBytes()).isSameAs(broken);
        }

        @Test
        void toStringNeverShowsTheTitle() {
            ValidatedVideoUpload upload = validator.validate("private title", "video/mp4", stream(mp4(64)));

            assertThat(upload.toString()).isEqualTo("ValidatedVideoUpload[format=MP4]");
        }

        @Test
        void requiresContent() {
            assertThatThrownBy(() -> validator.validate(TITLE, "video/mp4", null))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    private static void assertRejected(Runnable action, Reason reason, String message) {
        assertThatThrownBy(action::run)
                .isExactlyInstanceOf(VideoUploadRejectedException.class)
                .hasMessage(message)
                .satisfies(ex -> assertThat(((VideoUploadRejectedException) ex).reason()).isEqualTo(reason));
    }

    /** A valid MP4 start followed by deterministic pseudo-random bytes, {@code length} in total. */
    static byte[] mp4(int length) {
        return padded(REAL_MP4, length);
    }

    static byte[] webm(int length) {
        return padded(REAL_WEBM, length);
    }

    private static byte[] padded(byte[] header, int length) {
        byte[] bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        System.arraycopy(header, 0, bytes, 0, Math.min(header.length, length));
        return bytes;
    }

    private static InputStream stream(byte[] bytes) {
        return new ByteArrayInputStream(bytes);
    }

    private static byte[] readInSmallChunks(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[13];
        for (int read; (read = in.read(chunk, 0, chunk.length)) != -1; ) {
            out.write(chunk, 0, read);
        }
        return out.toByteArray();
    }

    /** Returns at most {@code maxPerRead} bytes per call, like a slow network stream. */
    static final class TricklingStream extends InputStream {

        private final ByteArrayInputStream source;
        private final int maxPerRead;

        TricklingStream(byte[] bytes, int maxPerRead) {
            this.source = new ByteArrayInputStream(bytes);
            this.maxPerRead = maxPerRead;
        }

        @Override
        public int read() {
            return source.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int count) {
            return source.read(buffer, offset, Math.min(count, maxPerRead));
        }
    }

    /** Counts the bytes read and records whether it was closed. */
    static final class TrackingStream extends ByteArrayInputStream {

        long bytesRead;
        boolean closed;

        TrackingStream(byte[] bytes) {
            super(bytes);
        }

        @Override
        public synchronized int read() {
            int value = super.read();
            if (value >= 0) {
                bytesRead++;
            }
            return value;
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int count) {
            int read = super.read(buffer, offset, count);
            if (read > 0) {
                bytesRead += read;
            }
            return read;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** Delivers {@code prefix}, then fails like a dropped connection. */
    private static final class FailingStream extends InputStream {

        private final ByteArrayInputStream prefix;
        private final IOException failure;

        FailingStream(byte[] prefix, IOException failure) {
            this.prefix = new ByteArrayInputStream(prefix);
            this.failure = failure;
        }

        @Override
        public int read() throws IOException {
            int value = prefix.read();
            if (value < 0) {
                throw failure;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int count) throws IOException {
            int read = prefix.read(buffer, offset, count);
            if (read < 0) {
                throw failure;
            }
            return read;
        }
    }
}
