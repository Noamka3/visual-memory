package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.TestVideoContent.mp4;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.infrastructure.TestVideoStorage;
import dev.visualmemory.video.infrastructure.UploadVideoServiceConfiguration;
import dev.visualmemory.video.infrastructure.VideoStorageLock;
import dev.visualmemory.video.infrastructure.VideoUploadConfiguration;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * {@link UploadVideoServiceConfiguration} passes the configured upload limit (VIDEO_MAX_UPLOAD_SIZE)
 * to the storage, and the context's clock to the service. The full wiring against a real database is
 * in {@link UploadVideoServiceIntegrationTest}.
 */
class UploadVideoServiceWiringTest {

    private static final int ONE_MIB = 1024 * 1024;
    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07Z");

    @TempDir
    private Path root;

    private final VideoRepository videos = mock(VideoRepository.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(VideoUploadConfiguration.class, UploadVideoServiceConfiguration.class)
            .withBean(VideoStorageLock.class, () -> VideoStorageLock.take(root))
            .withBean(VideoFiles.class,
                    () -> new VideoFiles(TestVideoStorage.in(root), new InMemoryUnattachedFiles()))
            .withBean(VideoRepository.class, () -> videos)
            .withBean(IngestionJobRepository.class, () -> mock(IngestionJobRepository.class))
            .withBean(FolderRepository.class, () -> mock(FolderRepository.class))
            .withBean(PlatformTransactionManager.class, () -> transactionManager)
            .withBean(Clock.class, () -> Clock.fixed(NOW, ZoneOffset.UTC))
            .withPropertyValues("app.video-upload.max-size=1MB",
                    "app.video-upload.max-concurrent=4", "app.video-upload.min-free-space=0B");

    @BeforeEach
    void beginSucceeds() {
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus(true));
    }

    @Test
    void theStorageLimitIsTheConfiguredUploadSize() {
        contextRunner.run(context -> {
            UploadVideoService service = context.getBean(UploadVideoService.class);

            assertThat(service.upload("At the limit", "video/mp4", new ByteArrayInputStream(mp4(ONE_MIB)), null))
                    .isNotNull();
            assertThatThrownBy(() -> service.upload(
                    "Over the limit", "video/mp4", new ByteArrayInputStream(mp4(ONE_MIB + 1)), null))
                    .isExactlyInstanceOf(VideoFileTooLargeException.class)
                    .isInstanceOfSatisfying(VideoFileTooLargeException.class,
                            ex -> assertThat(ex.maxBytes()).isEqualTo(ONE_MIB));
        });
    }

    @Test
    void theVideoIsCreatedAtTheTimeOfTheContextsClock() {
        contextRunner.run(context -> {
            context.getBean(UploadVideoService.class).upload("Lecture", "video/mp4", new ByteArrayInputStream(mp4(1000)), null);

            ArgumentCaptor<Video> video = ArgumentCaptor.forClass(Video.class);
            verify(videos).add(video.capture());
            assertThat(video.getValue().createdAt()).isEqualTo(NOW);
        });
    }
}
