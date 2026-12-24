package dev.visualmemory.video.domain;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Opaque key of a stored video file, always {@code videos/<lowercase uuid>.<mp4|webm>}.
 *
 * <p>Only the server creates keys ({@link #forVideo}); the pattern matches
 * {@code videos_storage_key_check}, so a key can never contain a client-supplied path.
 */
public record StorageKey(String value) {

    private static final Pattern VALID_KEY = Pattern.compile(
            "videos/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(mp4|webm)");

    public StorageKey {
        Objects.requireNonNull(value, "storage key is required");
        if (!VALID_KEY.matcher(value).matches()) {
            throw new IllegalArgumentException("storage key has an invalid format");
        }
    }

    public static StorageKey forVideo(VideoId videoId, VideoFormat format) {
        Objects.requireNonNull(videoId, "video id is required");
        Objects.requireNonNull(format, "format is required");
        return new StorageKey("videos/" + videoId.value() + "." + format.extension());
    }

    @Override
    public String toString() {
        return value;
    }
}
