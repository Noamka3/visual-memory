package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockPart;

class UploadRequestPartsTest {

    private static final String TITLE = "a private title";

    @Test
    void toStringNeverShowsTheTitle() {
        MockPart file = new MockPart(UploadRequestParts.FILE, "video.mp4", new byte[0]);

        UploadRequestParts parts = new UploadRequestParts(TITLE, file, null);

        assertThat(parts.title()).isEqualTo(TITLE);
        assertThat(parts.toString()).isEqualTo("UploadRequestParts[title=hidden]");
    }
}
