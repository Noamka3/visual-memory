package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.VideoUploadRejectedException.Reason.CONTENT_TYPE_MISMATCH;
import static dev.visualmemory.video.application.VideoUploadRejectedException.Reason.EMPTY_FILE;
import static dev.visualmemory.video.application.VideoUploadRejectedException.Reason.INVALID_TITLE;
import static dev.visualmemory.video.application.VideoUploadRejectedException.Reason.UNRECOGNIZED_CONTENT;
import static dev.visualmemory.video.application.VideoUploadRejectedException.Reason.UNSUPPORTED_CONTENT_TYPE;

import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoTitle;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;

/**
 * Validates an upload before it is stored: the title, the declared content type and the
 * container format found in the first bytes.
 *
 * <p>Checks, in order (the cheap ones first, so an invalid title reads nothing):
 * <ol>
 *   <li>The title follows {@link VideoTitle}'s rules.</li>
 *   <li>The declared content type is {@code video/mp4} or {@code video/webm}; parameters and
 *       letter case are ignored.</li>
 *   <li>The content is not empty.</li>
 *   <li>The first {@value #PREFIX_BYTES} bytes are recognized as MP4 or WebM
 *       ({@link VideoFormatDetector}).</li>
 *   <li>The declared and detected formats are the same.</li>
 * </ol>
 *
 * <p>MVP policy: requiring the declared type to match the content is deliberate and may reject
 * some valid files, for example a client that sends {@code application/octet-stream}. The file
 * name and extension are never used.
 *
 * <p>Size is not checked here: Spring's multipart limits and {@link VideoFileStorage#store}
 * enforce it on the bytes actually received, not on a size the client declares.
 *
 * <p>Stream ownership: the caller opens and closes {@code content}. At most {@value #PREFIX_BYTES}
 * bytes are read here. The returned upload's stream replays them and then continues with the
 * caller's stream, and it never closes the caller's stream.
 */
public final class VideoUploadValidator {

    /** The real headers checked were 32 to 40 bytes; a header that does not fit is rejected. */
    public static final int PREFIX_BYTES = 4096;

    public ValidatedVideoUpload validate(String title, String declaredContentType, InputStream content) {
        VideoTitle videoTitle = parseTitle(title);
        VideoFormat declared = parseDeclaredFormat(declaredContentType);
        Objects.requireNonNull(content, "content is required");

        byte[] prefix = readPrefix(content);
        if (prefix.length == 0) {
            throw new VideoUploadRejectedException(EMPTY_FILE, "video file is empty");
        }
        VideoFormat detected = VideoFormatDetector.detect(prefix)
                .orElseThrow(() -> new VideoUploadRejectedException(
                        UNRECOGNIZED_CONTENT, "content is not a recognized MP4 or WebM video"));
        if (detected != declared) {
            throw new VideoUploadRejectedException(
                    CONTENT_TYPE_MISMATCH, "declared content type does not match the video content");
        }
        InputStream completeContent = new SequenceInputStream(
                new ByteArrayInputStream(prefix), new NonClosingInputStream(content));
        return new ValidatedVideoUpload(videoTitle, detected, completeContent);
    }

    /** {@link VideoTitle}'s messages are fixed texts, so they are safe to pass on. */
    private static VideoTitle parseTitle(String title) {
        if (title == null) {
            throw new VideoUploadRejectedException(INVALID_TITLE, "title is required");
        }
        try {
            return new VideoTitle(title);
        } catch (IllegalArgumentException ex) {
            throw new VideoUploadRejectedException(INVALID_TITLE, ex.getMessage());
        }
    }

    private static VideoFormat parseDeclaredFormat(String contentType) {
        String mediaType = contentType == null ? "" : normalizedMediaType(contentType);
        return Arrays.stream(VideoFormat.values())
                .filter(format -> format.mimeType().equals(mediaType))
                .findFirst()
                .orElseThrow(() -> new VideoUploadRejectedException(
                        UNSUPPORTED_CONTENT_TYPE, "content type must be video/mp4 or video/webm"));
    }

    /**
     * The media type in lower case, without parameters and without the optional whitespace HTTP
     * allows around it (space and tab only).
     */
    private static String normalizedMediaType(String contentType) {
        int parameters = contentType.indexOf(';');
        String mediaType = parameters < 0 ? contentType : contentType.substring(0, parameters);
        return trimSpacesAndTabs(mediaType).toLowerCase(Locale.ROOT);
    }

    private static String trimSpacesAndTabs(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isSpaceOrTab(value.charAt(start))) {
            start++;
        }
        while (end > start && isSpaceOrTab(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isSpaceOrTab(char character) {
        return character == ' ' || character == '\t';
    }

    /** {@code readNBytes} keeps reading until the prefix is full or the stream ends. */
    private static byte[] readPrefix(InputStream content) {
        try {
            return content.readNBytes(PREFIX_BYTES);
        } catch (IOException ex) {
            throw new VideoUploadReadException("could not read the video content", ex);
        }
    }

    /**
     * {@link SequenceInputStream} closes each stream it reaches the end of (verified in the JDK
     * source); this wrapper keeps the caller's stream open, so the caller stays its only closer.
     */
    private static final class NonClosingInputStream extends FilterInputStream {

        NonClosingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() {
            // The caller owns and closes the underlying stream.
        }
    }
}
