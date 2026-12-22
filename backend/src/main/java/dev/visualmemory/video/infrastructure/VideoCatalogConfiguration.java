package dev.visualmemory.video.infrastructure;

import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.application.VideoCatalogService;
import dev.visualmemory.video.domain.VideoRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/** Wires {@link VideoCatalogService}, which is plain Java like the other application services. */
@Configuration(proxyBeanMethods = false)
public class VideoCatalogConfiguration {

    @Bean
    VideoCatalogService videoCatalogService(
            VideoRepository videos, IngestionJobRepository jobs, PlatformTransactionManager transactionManager) {
        return new VideoCatalogService(videos, jobs, transactionManager);
    }
}
