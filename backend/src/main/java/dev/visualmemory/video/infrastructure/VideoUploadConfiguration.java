package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.FreeDiskSpace;
import dev.visualmemory.video.application.UploadCapacity;
import dev.visualmemory.video.application.VideoUploadValidator;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.MultipartConfigElement;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartResolver;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;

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
 * are not used.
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

    /** Both copies of an upload are in the storage directory, so there is only one disk to ask. */
    @Bean
    UploadCapacity uploadCapacity(VideoUploadProperties properties, VideoStorageLock lock) {
        FreeDiskSpace disk = () -> StorageDirectories.freeSpace(lock.root());
        return new UploadCapacity(properties.maxConcurrent(), properties.minFreeSpace().toBytes(), disk);
    }

    /** Named as Spring MVC looks for it; Spring Boot then does not create its own. */
    @Bean
    MultipartResolver multipartResolver() {
        return new RequestsOnlyMultipartResolver();
    }

    /**
     * Receives the body of an upload for the request itself, and never for its error page. A request that
     * was refused already (another website, a foreign host name, a path that Tomcat does not serve) goes to
     * the error page with its body still unread. By default Spring would receive it there completely, so any
     * website could fill the disk with uploads that are refused only at their end.
     */
    private static final class RequestsOnlyMultipartResolver extends StandardServletMultipartResolver {

        @Override
        public boolean isMultipart(HttpServletRequest request) {
            return request.getDispatcherType() != DispatcherType.ERROR && super.isMultipart(request);
        }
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
