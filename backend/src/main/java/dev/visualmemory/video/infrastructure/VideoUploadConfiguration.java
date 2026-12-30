package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.VideoUploadValidator;
import jakarta.servlet.MultipartConfigElement;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

/**
 * Wires the upload validator and derives the servlet multipart limits from the upload limit
 * ({@link VideoUploadProperties#maxSize()}). The validator does not check size: these limits and
 * the storage, which gets the same limit in {@link UploadVideoServiceConfiguration}, enforce it.
 *
 * <ul>
 *   <li>File part limit: exactly the upload limit. Tomcat enforces it while parsing, on the bytes
 *       it receives, so a size declared by the client is never trusted.</li>
 *   <li>Request limit: the upload limit plus {@link #MULTIPART_OVERHEAD} for part boundaries, part
 *       headers (Tomcat allows 512 bytes each by default) and the title field.</li>
 *   <li>File size threshold 0: every part goes to a temporary file, never into memory. The upload is
 *       therefore written to disk twice (temporary file, then video storage).</li>
 *   <li>Location: {@code .requests/} in the storage directory. Tomcat's own temporary directory has
 *       another name at every start, so nobody would find the files that a crash leaves there.</li>
 * </ul>
 *
 * <p>Spring Boot's auto-configuration creates its own {@link MultipartConfigElement} only when none
 * is defined, so this one replaces it and the {@code spring.servlet.multipart.*} size properties
 * are not used. The multipart resolver itself still comes from the auto-configuration.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(VideoUploadProperties.class)
public class VideoUploadConfiguration {

    static final DataSize MULTIPART_OVERHEAD = DataSize.ofMegabytes(1);
    static final String REQUESTS_DIRECTORY = ".requests";
    /** As Tomcat names the temporary files of a multipart request. */
    private static final Pattern REQUEST_FILE_NAME = Pattern.compile("upload_[0-9a-f_]+_[0-9]+\\.tmp");
    private static final int ALWAYS_WRITE_TO_DISK = 0;

    @Bean
    VideoUploadValidator videoUploadValidator() {
        return new VideoUploadValidator();
    }

    @Bean
    MultipartConfigElement multipartConfigElement(VideoUploadProperties properties, VideoStorageLock lock) {
        Path requests = StorageDirectories.realSubdirectory(lock.root(), REQUESTS_DIRECTORY);
        StorageDirectories.removeLeftovers(requests, REQUEST_FILE_NAME);
        long maxFileBytes = properties.maxSize().toBytes();
        long maxRequestBytes = maxFileBytes + MULTIPART_OVERHEAD.toBytes();
        return new MultipartConfigElement(
                requests.toString(), maxFileBytes, maxRequestBytes, ALWAYS_WRITE_TO_DISK);
    }
}
