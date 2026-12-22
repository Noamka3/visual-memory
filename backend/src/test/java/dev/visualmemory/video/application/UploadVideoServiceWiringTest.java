package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.VideoUploadValidatorTest.mp4;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.infrastructure.LocalVideoFileStorage;
import dev.visualmemory.video.infrastructure.UploadVideoServiceConfiguration;
import dev.visualmemory.video.infrastructure.VideoUploadConfiguration;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * {@link UploadVideoServiceConfiguration} passes the configured upload limit (VIDEO_MAX_UPLOAD_SIZE)
 * to the storage. The full wiring against a real database is in {@link UploadVideoServiceIntegrationTest}.
 */
class UploadVideoServiceWiringTest {

    private static final int ONE_MIB = 1024 * 1024;

    @TempDir
    private Path root;

    @Test
    void theStorageLimitIsTheConfiguredUploadSize() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus(true));

        new ApplicationContextRunner()
                .withUserConfiguration(VideoUploadConfiguration.class, UploadVideoServiceConfiguration.class)
                .withBean(VideoFileStorage.class, () -> new LocalVideoFileStorage(root))
                .withBean(VideoRepository.class, () -> mock(VideoRepository.class))
                .withBean(IngestionJobRepository.class, () -> mock(IngestionJobRepository.class))
                .withBean(PlatformTransactionManager.class, () -> transactionManager)
                .withBean(Clock.class, Clock::systemUTC)
                .withPropertyValues("app.video-upload.max-size=1MB")
                .run(context -> {
                    UploadVideoService service = context.getBean(UploadVideoService.class);

                    assertThat(service.upload("At the limit", "video/mp4", new ByteArrayInputStream(mp4(ONE_MIB))))
                            .isNotNull();
                    assertThatThrownBy(() -> service.upload(
                            "Over the limit", "video/mp4", new ByteArrayInputStream(mp4(ONE_MIB + 1))))
                            .isExactlyInstanceOf(VideoFileTooLargeException.class)
                            .satisfies(ex -> assertThat(((VideoFileTooLargeException) ex).maxBytes()).isEqualTo(ONE_MIB));
                });
    }
}
