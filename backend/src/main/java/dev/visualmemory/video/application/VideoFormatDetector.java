package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.VideoFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Identifies the container format from the first bytes of a file.
 *
 * <p>This is an initial identification of the container, not a validation of the video. A match
 * shows only that the file starts like an MP4 or WebM file. It does not show that the rest of the
 * file is valid or complete, that it contains video at all, that its codecs play in a browser, or
 * that it is safe for a decoder. The file stays untrusted input.
 */
public final class VideoFormatDetector {

    private VideoFormatDetector() {
    }

    /** @param prefix the first bytes of the file; its length is the number of bytes read */
    public static Optional<VideoFormat> detect(byte[] prefix) {
        Objects.requireNonNull(prefix, "prefix is required");
        if (Mp4Signature.matches(prefix)) {
            return Optional.of(VideoFormat.MP4);
        }
        if (WebmSignature.matches(prefix)) {
            return Optional.of(VideoFormat.WEBM);
        }
        return Optional.empty();
    }
}
