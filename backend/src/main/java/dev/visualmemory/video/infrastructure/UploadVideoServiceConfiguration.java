package dev.visualmemory.video.infrastructure;

import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.application.UploadVideoService;
import dev.visualmemory.video.application.VideoFileStorage;
import dev.visualmemory.video.application.VideoUploadValidator;
import dev.visualmemory.video.domain.VideoRepository;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Wires {@link UploadVideoService}. The upload limit comes from the same setting as the multipart
 * limits ({@link VideoUploadProperties}), so the storage enforces exactly the configured size.
 * Kept apart from {@link VideoUploadConfiguration}, which needs no database.
 */
@Configuration(proxyBeanMethods = false)
public class UploadVideoServiceConfiguration {

    @Bean
    UploadVideoService uploadVideoService(
            VideoUploadValidator validator,
            VideoFileStorage storage,
            VideoRepository videos,
            IngestionJobRepository jobs,
            FolderRepository folders,
            PlatformTransactionManager transactionManager,
            Clock clock,
            VideoUploadProperties uploadProperties) {
        return new UploadVideoService(validator, storage, videos, jobs, folders, transactionManager, clock,
                uploadProperties.maxSize().toBytes());
    }
}
