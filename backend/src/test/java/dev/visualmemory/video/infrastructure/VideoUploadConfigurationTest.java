package dev.visualmemory.video.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.application.UploadCapacity;
import dev.visualmemory.video.application.UploadRefusedException;
import dev.visualmemory.video.application.VideoUploadValidator;
import jakarta.servlet.MultipartConfigElement;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.servlet.autoconfigure.MultipartAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.util.unit.DataSize;

/** One setting drives the upload limit and the servlet multipart limits. */
class VideoUploadConfigurationTest {

    private static final long ONE_MIB = 1024L * 1024;
    private static final long ONE_GIB = 1024L * ONE_MIB;

    @TempDir
    private static Path root;

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MultipartAutoConfiguration.class))
            .withUserConfiguration(VideoStorageConfiguration.class,
                    TestVideoStorage.IdentifierWithoutDatabase.class, VideoUploadConfiguration.class)
            .withPropertyValues("app.video-storage.dir=" + root,
                    "app.video-upload.max-concurrent=4", "app.video-upload.min-free-space=0B");

    @Test
    void theDefaultPlaceholderResolvesToOneGibibyte() {
        contextRunner.withPropertyValues("app.video-upload.max-size=${VIDEO_MAX_UPLOAD_SIZE:1GB}").run(context -> {
            assertThat(context.getBean(VideoUploadProperties.class).maxSize().toBytes()).isEqualTo(ONE_GIB);
            assertThat(context.getBean(MultipartConfigElement.class).getMaxFileSize()).isEqualTo(ONE_GIB);
        });
    }

    @Test
    void derivesTheMultipartLimitsFromTheUploadLimitAndReplacesSpringBootsOwn() {
        contextRunner.withPropertyValues("app.video-upload.max-size=200MB",
                "spring.servlet.multipart.max-file-size=5MB").run(context -> {
            assertThat(context).hasSingleBean(MultipartConfigElement.class);
            assertThat(context).hasSingleBean(VideoUploadValidator.class);
            MultipartConfigElement multipart = context.getBean(MultipartConfigElement.class);
            assertThat(multipart.getMaxFileSize()).isEqualTo(200 * ONE_MIB);
            assertThat(multipart.getMaxRequestSize()).isEqualTo(200 * ONE_MIB + ONE_MIB);
            assertThat(multipart.getFileSizeThreshold()).as("file parts always go to disk").isZero();
        });
    }

    /** A fixed place, so that the next start finds what a crash has left behind. */
    @Test
    void requestsAreReceivedInsideTheStorageDirectoryWhichIsEmptiedAtTheStart() throws IOException {
        Path requests = Files.createDirectories(root.resolve(".requests"));
        Files.writeString(requests.resolve("upload_5a1f0c1e_7b52_4b5e_9d5e_2f1d3c4b5a69_00000001.tmp"), "half a request");
        Path other = Files.writeString(requests.resolve("upload_notes.tmp"), "not ours");

        contextRunner.withPropertyValues("app.video-upload.max-size=1MB").run(context -> {
            String location = context.getBean(MultipartConfigElement.class).getLocation();
            assertThat(Path.of(location)).isEqualTo(requests.toRealPath());
            assertThat(requests).isDirectoryContaining(other::equals);
            try (Stream<Path> left = Files.list(requests)) {
                assertThat(left).containsExactly(other);
            }
        });
        Files.delete(other);
    }

    @Test
    void aLinkInPlaceOfTheDirectoryForRequestsStopsTheStart(@TempDir Path linked) throws IOException {
        Path elsewhere = Files.createDirectory(linked.resolve("elsewhere"));
        Path storage = Files.createDirectory(linked.resolve("storage"));
        Files.createSymbolicLink(storage.resolve(".requests"), elsewhere);

        contextRunner.withPropertyValues("app.video-upload.max-size=1MB", "app.video-storage.dir=" + storage)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void theEnvironmentVariableOverridesTheDefault() {
        contextRunner.withPropertyValues("app.video-upload.max-size=${VIDEO_MAX_UPLOAD_SIZE:1GB}",
                "VIDEO_MAX_UPLOAD_SIZE=2GB").run(context ->
                assertThat(context.getBean(MultipartConfigElement.class).getMaxFileSize()).isEqualTo(2 * ONE_GIB));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1KB", "1048575B", "11GB", "10241MB", "-1MB"})
    void aSizeOutsideTheAllowedRangeStopsTheStartupWithoutEchoingIt(String value) {
        contextRunner.withPropertyValues("app.video-upload.max-size=" + value).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessage("VIDEO_MAX_UPLOAD_SIZE (app.video-upload.max-size) must be between 1MB and 10GB.");
        });
    }

    @Test
    void anEmptyEnvironmentVariableStopsTheStartup() {
        contextRunner.withPropertyValues("app.video-upload.max-size=${VIDEO_MAX_UPLOAD_SIZE:1GB}",
                "VIDEO_MAX_UPLOAD_SIZE=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessage("VIDEO_MAX_UPLOAD_SIZE (app.video-upload.max-size) is required.");
        });
    }

    @Test
    void theBoundariesOfTheRangeAreAllowed() {
        assertThat(limitedTo(DataSize.ofMegabytes(1)).maxSize().toBytes()).isEqualTo(ONE_MIB);
        assertThat(limitedTo(DataSize.ofGigabytes(10)).maxSize().toBytes()).isEqualTo(10 * ONE_GIB);
    }

    @Test
    void aMissingSizeIsRejected() {
        assertThatThrownBy(() -> limitedTo(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("VIDEO_MAX_UPLOAD_SIZE (app.video-upload.max-size) is required.");
    }

    @Test
    void theDefaultsAreFourUploadsAndFiveGibibytes() {
        contextRunner.withPropertyValues("app.video-upload.max-size=1MB",
                        "app.video-upload.max-concurrent=${VIDEO_MAX_CONCURRENT_UPLOADS:4}",
                        "app.video-upload.min-free-space=${VIDEO_MIN_FREE_DISK_SPACE:5GB}")
                .run(context -> {
                    VideoUploadProperties properties = context.getBean(VideoUploadProperties.class);
                    assertThat(properties.maxConcurrent()).isEqualTo(4);
                    assertThat(properties.minFreeSpace().toBytes()).isEqualTo(5 * ONE_GIB);
                });
    }

    @ParameterizedTest
    @CsvSource({
            "max-concurrent=0, VIDEO_MAX_CONCURRENT_UPLOADS (app.video-upload.max-concurrent) must be between 1 and 50.",
            "max-concurrent=-1, VIDEO_MAX_CONCURRENT_UPLOADS (app.video-upload.max-concurrent) must be between 1 and 50.",
            "max-concurrent=51, VIDEO_MAX_CONCURRENT_UPLOADS (app.video-upload.max-concurrent) must be between 1 and 50.",
            "min-free-space=-1B, VIDEO_MIN_FREE_DISK_SPACE (app.video-upload.min-free-space) must be between 0B and 10TB.",
            "min-free-space=11TB, VIDEO_MIN_FREE_DISK_SPACE (app.video-upload.min-free-space) must be between 0B and 10TB.",
            "min-free-space=, VIDEO_MIN_FREE_DISK_SPACE (app.video-upload.min-free-space) must be between 0B and 10TB."})
    void anImpossibleLimitStopsTheStart(String setting, String message) {
        contextRunner.withPropertyValues("app.video-upload.max-size=1MB", "app.video-upload." + setting).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessage(message);
        });
    }

    /** The disk of the storage directory is asked, each time. */
    @Test
    void aReserveLargerThanTheDiskRefusesEveryUpload() {
        contextRunner.withPropertyValues("app.video-upload.max-size=1MB", "app.video-upload.min-free-space=10TB")
                .run(context -> assertThatThrownBy(() -> context.getBean(UploadCapacity.class).enter(1))
                        .isInstanceOf(UploadRefusedException.class));
        contextRunner.withPropertyValues("app.video-upload.max-size=1MB").run(context ->
                assertThatNoException().isThrownBy(() -> context.getBean(UploadCapacity.class).enter(1)));
    }

    private static VideoUploadProperties limitedTo(DataSize maxSize) {
        return new VideoUploadProperties(maxSize, 4, DataSize.ofBytes(0));
    }
}
