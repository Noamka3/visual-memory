package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.VideoFileStorage;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the local video storage. The directory is reserved, checked and freed of leftovers while the beans
 * are created, which is before the web server accepts the first request.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(VideoStorageProperties.class)
public class VideoStorageConfiguration {

    @Bean
    VideoStorageLock videoStorageLock(VideoStorageProperties properties) {
        return VideoStorageLock.take(properties.root());
    }

    /**
     * Takes the lock and the identifier as parameters, so that no video file is changed unless this backend is
     * the only one here, and the directory belongs to its database.
     */
    @Bean
    VideoFileStorage videoFileStorage(VideoStorageLock lock, StorageId id) {
        LocalVideoFileStorage storage = new LocalVideoFileStorage(lock.root(), id);
        storage.removeLeftovers();
        return storage;
    }
}
