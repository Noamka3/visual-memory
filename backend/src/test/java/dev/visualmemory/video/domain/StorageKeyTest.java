package dev.visualmemory.video.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StorageKeyTest {

    private static final VideoId VIDEO_ID = new VideoId(UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"));

    @Test
    void isDerivedFromTheVideoIdAndFormat() {
        assertThat(StorageKey.forVideo(VIDEO_ID, VideoFormat.MP4).value())
                .isEqualTo("videos/0f8fad5b-d9cb-469f-a165-70867728950e.mp4");
        assertThat(StorageKey.forVideo(VIDEO_ID, VideoFormat.WEBM).value())
                .isEqualTo("videos/0f8fad5b-d9cb-469f-a165-70867728950e.webm");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "../etc/passwd",
        "/videos/0f8fad5b-d9cb-469f-a165-70867728950e.mp4",
        "videos/../0f8fad5b-d9cb-469f-a165-70867728950e.mp4",
        "videos/0f8fad5b-d9cb-469f-a165-70867728950e.mp4/../x",
        "videos/0F8FAD5B-D9CB-469F-A165-70867728950E.mp4",
        "videos/0f8fad5b-d9cb-469f-a165-70867728950e.avi",
        "videos/0f8fad5b-d9cb-469f-a165-70867728950e",
        "other/0f8fad5b-d9cb-469f-a165-70867728950e.mp4",
        "videos/not-a-uuid.mp4",
        "videos/0f8fad5b-d9cb-469f-a165-70867728950e.mp4\n"
    })
    void rejectsAnythingButTheServerFormat(String value) {
        assertThatIllegalArgumentException().isThrownBy(() -> new StorageKey(value))
                .withMessage("storage key has an invalid format");
    }

    @Test
    void rejectsNulls() {
        assertThatNullPointerException().isThrownBy(() -> new StorageKey(null));
        assertThatNullPointerException().isThrownBy(() -> StorageKey.forVideo(null, VideoFormat.MP4));
        assertThatNullPointerException().isThrownBy(() -> StorageKey.forVideo(VIDEO_ID, null));
    }
}
