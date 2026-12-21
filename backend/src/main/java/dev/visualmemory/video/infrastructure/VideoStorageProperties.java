package dev.visualmemory.video.infrastructure;

import jakarta.validation.constraints.NotBlank;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Location of the local video storage ({@code app.video-storage.*}).
 *
 * <p>A relative directory is resolved against the process's working directory, so the same
 * value points elsewhere when the backend starts from another directory. The resolved absolute
 * path is logged at startup.
 */
@Validated
@ConfigurationProperties("app.video-storage")
public record VideoStorageProperties(@NotBlank String dir) {

    static final String SETTING = "VIDEO_STORAGE_DIR (app.video-storage.dir)";

    /** The configured directory as a path; the error message never echoes the value. */
    public Path root() {
        try {
            return Path.of(dir.strip());
        } catch (InvalidPathException ex) {
            throw new IllegalStateException(SETTING + " is not a valid path.");
        }
    }
}
