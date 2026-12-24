package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.VideoUploadValidator;
import jakarta.servlet.MultipartConfigElement;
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
 *   <li>File size threshold 0: every file part goes to a temporary file in the servlet container's
 *       temporary directory, never into memory. The upload is therefore written to disk twice
 *       (temporary file, then video storage).</li>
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
    private static final String CONTAINER_TEMPORARY_DIRECTORY = "";
    private static final int ALWAYS_WRITE_TO_DISK = 0;

    @Bean
    VideoUploadValidator videoUploadValidator() {
        return new VideoUploadValidator();
    }

    @Bean
    MultipartConfigElement multipartConfigElement(VideoUploadProperties properties) {
        long maxFileBytes = properties.maxSize().toBytes();
        long maxRequestBytes = maxFileBytes + MULTIPART_OVERHEAD.toBytes();
        return new MultipartConfigElement(
                CONTAINER_TEMPORARY_DIRECTORY, maxFileBytes, maxRequestBytes, ALWAYS_WRITE_TO_DISK);
    }
}
