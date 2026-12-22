package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.VideoContentService;
import dev.visualmemory.video.application.VideoFileStorage;
import dev.visualmemory.video.domain.VideoRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/** Wires {@link VideoContentService}, which is plain Java like the other application services. */
@Configuration(proxyBeanMethods = false)
public class VideoContentConfiguration {

    @Bean
    VideoContentService videoContentService(
            VideoRepository videos, VideoFileStorage storage, PlatformTransactionManager transactionManager) {
        return new VideoContentService(videos, storage, transactionManager);
    }
}
