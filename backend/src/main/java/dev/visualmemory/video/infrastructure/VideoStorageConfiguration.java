package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.VideoFileStorage;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the local video storage; the directory is checked when the application starts. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(VideoStorageProperties.class)
public class VideoStorageConfiguration {

    @Bean
    VideoFileStorage videoFileStorage(VideoStorageProperties properties) {
        return new LocalVideoFileStorage(properties.root());
    }
}
