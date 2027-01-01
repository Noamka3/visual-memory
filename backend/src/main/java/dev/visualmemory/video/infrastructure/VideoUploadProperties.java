package dev.visualmemory.video.infrastructure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Upload limits ({@code app.video-upload.*}).
 *
 * <p>{@code maxSize} is the largest accepted video file, {@code maxConcurrent} the number of uploads that may
 * run at once, and {@code minFreeSpace} what uploads leave free on the disk ({@code UploadCapacity}). Sizes use binary units: {@code 1GB} is
 * 1,073,741,824 bytes. The allowed range guards against typos and keeps the derived multipart
 * request limit far from overflow. This record's own error messages never echo the configured
 * value. A value that is not a size at all never reaches the record: Spring Boot rejects it while
 * binding, and its message quotes the value.
 */
@ConfigurationProperties("app.video-upload")
public record VideoUploadProperties(DataSize maxSize, int maxConcurrent, DataSize minFreeSpace) {

    static final DataSize MIN_SIZE = DataSize.ofMegabytes(1);
    static final DataSize MAX_SIZE = DataSize.ofGigabytes(10);
    static final String SETTING = "VIDEO_MAX_UPLOAD_SIZE (app.video-upload.max-size)";
    /** Each upload keeps one of Tomcat's 200 threads, and the rest of the API needs some too. */
    static final int MAX_CONCURRENT = 50;
    static final DataSize LARGEST_RESERVE = DataSize.ofTerabytes(10);

    public VideoUploadProperties {
        if (maxSize == null) {
            throw new IllegalStateException(SETTING + " is required.");
        }
        if (maxSize.compareTo(MIN_SIZE) < 0 || maxSize.compareTo(MAX_SIZE) > 0) {
            throw new IllegalStateException(SETTING + " must be between 1MB and 10GB.");
        }
        if (maxConcurrent < 1 || maxConcurrent > MAX_CONCURRENT) {
            throw new IllegalStateException(
                    "VIDEO_MAX_CONCURRENT_UPLOADS (app.video-upload.max-concurrent) must be between 1 and 50.");
        }
        if (minFreeSpace == null || minFreeSpace.isNegative() || minFreeSpace.compareTo(LARGEST_RESERVE) > 0) {
            throw new IllegalStateException(
                    "VIDEO_MIN_FREE_DISK_SPACE (app.video-upload.min-free-space) must be between 0B and 10TB.");
        }
    }
}
