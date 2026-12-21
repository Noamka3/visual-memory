package dev.visualmemory.video.domain;

import static dev.visualmemory.video.domain.VideoStatus.FAILED;
import static dev.visualmemory.video.domain.VideoStatus.INDEXED;
import static dev.visualmemory.video.domain.VideoStatus.PROCESSING;
import static dev.visualmemory.video.domain.VideoStatus.UPLOADED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Checks every pair of statuses against the allowed transitions. */
class VideoStatusTest {

    private static final Map<VideoStatus, Set<VideoStatus>> ALLOWED = Map.of(
            UPLOADED, EnumSet.of(PROCESSING, FAILED),
            PROCESSING, EnumSet.of(INDEXED, FAILED),
            INDEXED, EnumSet.noneOf(VideoStatus.class),
            FAILED, EnumSet.noneOf(VideoStatus.class));

    @Test
    void allowsExactlyTheDocumentedTransitions() {
        for (VideoStatus from : VideoStatus.values()) {
            for (VideoStatus to : VideoStatus.values()) {
                assertThat(from.canTransitionTo(to))
                        .as("%s -> %s", from, to)
                        .isEqualTo(ALLOWED.get(from).contains(to));
            }
        }
    }

    @Test
    void valuesMatchTheDatabaseCheckConstraint() {
        assertThat(VideoStatus.values()).extracting(Enum::name)
                .containsExactly("UPLOADED", "PROCESSING", "INDEXED", "FAILED");
    }
}
