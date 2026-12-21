package dev.visualmemory.video.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class VideoFormatTest {

    @Test
    void mimeTypesMatchTheDatabaseCheckConstraint() {
        assertThat(VideoFormat.values()).extracting(VideoFormat::mimeType)
                .containsExactly("video/mp4", "video/webm");
    }

    @Test
    void extensionsMatchTheStorageKeyPattern() {
        assertThat(VideoFormat.values()).extracting(VideoFormat::extension).containsExactly("mp4", "webm");
    }
}
