package dev.visualmemory.video.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.application.VideoFileStorage;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The storage wiring: the configured directory is used, and bad settings stop the startup. */
class VideoStorageConfigurationTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner().withUserConfiguration(VideoStorageConfiguration.class);

    @TempDir
    private Path root;

    @Test
    void createsTheLocalStorageInTheConfiguredDirectory() {
        contextRunner.withPropertyValues("app.video-storage.dir=" + root).run(context -> {
            assertThat(context).hasSingleBean(VideoFileStorage.class);
            assertThat(context.getBean(VideoFileStorage.class)).isInstanceOf(LocalVideoFileStorage.class);
            assertThat(root.resolve(LocalVideoFileStorage.VIDEOS_DIRECTORY)).isDirectory();
        });
    }

    @Test
    void failsToStartWithoutADirectory() {
        contextRunner.withPropertyValues("app.video-storage.dir= ").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("app.video-storage.dir");
        });
    }

    @Test
    void anInvalidPathFailsWithoutEchoingTheValue() {
        VideoStorageProperties properties = new VideoStorageProperties("bad\0path");

        assertThatThrownBy(properties::root)
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) is not a valid path.")
                .hasNoCause();
    }

    @Test
    void surroundingSpacesAreIgnored() {
        assertThat(new VideoStorageProperties("  data/storage ").root()).isEqualTo(Path.of("data/storage"));
    }
}
