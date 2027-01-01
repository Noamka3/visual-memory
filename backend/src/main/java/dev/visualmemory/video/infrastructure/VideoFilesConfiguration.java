package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.UnattachedFiles;
import dev.visualmemory.video.application.VideoFileStorage;
import dev.visualmemory.video.application.VideoFiles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires {@link VideoFiles}. While the beans are created, which is before the first request, the storage
 * directory is matched with the database, and interrupted uploads and deletions are brought to their end.
 */
@Configuration(proxyBeanMethods = false)
public class VideoFilesConfiguration {

    @Bean
    StorageId storageId(VideoStorageLock lock, JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        return new StorageBinding(lock.root(), jdbc, new TransactionTemplate(transactionManager)).check();
    }

    @Bean
    VideoFiles videoFiles(VideoFileStorage storage, UnattachedFiles notes) {
        VideoFiles files = new VideoFiles(storage, notes);
        files.finishInterruptedWork();
        return files;
    }
}
