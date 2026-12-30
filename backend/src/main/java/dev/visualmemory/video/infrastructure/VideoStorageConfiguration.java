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

    /** Takes the lock as a parameter, so that no file is changed without it. */
    @Bean
    VideoFileStorage videoFileStorage(VideoStorageLock lock) {
        LocalVideoFileStorage storage = new LocalVideoFileStorage(lock.root());
        storage.removeLeftovers();
        return storage;
    }
}
