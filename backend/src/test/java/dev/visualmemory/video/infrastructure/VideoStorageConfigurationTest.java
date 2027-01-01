package dev.visualmemory.video.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.application.VideoFileStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The storage wiring: the configured directory is used, and bad settings stop the startup. */
class VideoStorageConfigurationTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner().withUserConfiguration(
                    VideoStorageConfiguration.class, TestVideoStorage.IdentifierWithoutDatabase.class);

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
    void removesLeftoversAtTheStart() throws IOException {
        Path incoming = Files.createDirectories(root.resolve(LocalVideoFileStorage.INCOMING_DIRECTORY));
        Files.writeString(incoming.resolve("0f8fad5b-d9cb-469f-a165-70867728950e.part"), "half a video");

        contextRunner.withPropertyValues("app.video-storage.dir=" + root).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(incoming).isEmptyDirectory();
        });
    }

    /** The leftovers could belong to an upload of the other backend. */
    @Test
    void aSecondBackendDoesNotStartAndChangesNothing() throws IOException {
        ApplicationContextRunner configured = contextRunner.withPropertyValues("app.video-storage.dir=" + root);
        Path upload = root.resolve(LocalVideoFileStorage.INCOMING_DIRECTORY)
                .resolve("0f8fad5b-d9cb-469f-a165-70867728950e.part");

        configured.run(first -> {
            Files.writeString(upload, "an upload that is running");
            configured.run(second -> {
                assertThat(second).hasFailed();
                assertThat(second.getStartupFailure()).rootCause().hasMessageContaining("already used by another");
            });
            assertThat(upload).hasContent("an upload that is running");
        });
        configured.run(afterTheFirst -> assertThat(afterTheFirst).hasNotFailed());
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
