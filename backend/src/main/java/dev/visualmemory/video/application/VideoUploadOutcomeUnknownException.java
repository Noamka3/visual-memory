package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.VideoId;
import java.util.Objects;

/**
 * The commit of an upload failed, and it is not known whether the video and its job were saved.
 *
 * <p>The stored file is kept: if the rows were committed, they point to it. If they were not, the
 * file is an orphan, which is accepted (ARCHITECTURE §10.4). The message is fixed; the cause may
 * contain database details: it never reaches a client, and logs name only its class and SQLSTATE,
 * never its message.
 */
public class VideoUploadOutcomeUnknownException extends RuntimeException {

    private final transient VideoId videoId;

    public VideoUploadOutcomeUnknownException(VideoId videoId, Throwable cause) {
        super("the outcome of the upload is unknown", cause);
        this.videoId = Objects.requireNonNull(videoId, "video id is required");
    }

    /** The id the video was given, so the outcome can be checked later. */
    public VideoId videoId() {
        return videoId;
    }
}
