package dev.visualmemory.video.infrastructure;

import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.application.VideoCatalogService;
import dev.visualmemory.video.application.VideoDeletionService;
import dev.visualmemory.video.application.VideoFileStorage;
import dev.visualmemory.video.application.VideoFolderService;
import dev.visualmemory.video.application.VideoRenameService;
import dev.visualmemory.video.domain.VideoRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Wires {@link VideoCatalogService}, {@link VideoFolderService}, {@link VideoRenameService} and
 * {@link VideoDeletionService}, which are plain Java like the other application services.
 */
@Configuration(proxyBeanMethods = false)
public class VideoCatalogConfiguration {

    @Bean
    VideoCatalogService videoCatalogService(
            VideoRepository videos, IngestionJobRepository jobs, PlatformTransactionManager transactionManager) {
        return new VideoCatalogService(videos, jobs, transactionManager);
    }

    @Bean
    VideoFolderService videoFolderService(
            VideoRepository videos, FolderRepository folders, PlatformTransactionManager transactionManager) {
        return new VideoFolderService(videos, folders, transactionManager);
    }

    @Bean
    VideoRenameService videoRenameService(VideoRepository videos) {
        return new VideoRenameService(videos);
    }

    @Bean
    VideoDeletionService videoDeletionService(
            VideoRepository videos,
            IngestionJobRepository jobs,
            VideoFileStorage storage,
            PlatformTransactionManager transactionManager) {
        return new VideoDeletionService(videos, jobs, storage, transactionManager);
    }
}
