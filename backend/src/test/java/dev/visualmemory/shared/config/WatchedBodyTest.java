package dev.visualmemory.shared.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import org.apache.coyote.InputBuffer;
import org.apache.tomcat.util.net.ApplicationBufferHandler;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/** When a client counts as too slow, with a clock that the test moves. */
class WatchedBodyTest {

    private static final int END = -1;
    /** 10 seconds of waiting, at 100 bytes per second. */
    private static final SlowRequestProperties LIMITS =
            new SlowRequestProperties(Duration.ofSeconds(5), Duration.ofSeconds(10), DataSize.ofBytes(100));

    private long nanos;
    private int nextPiece;
    private double nextWaitSeconds;
    private final WatchedBody body = new WatchedBody(new Client(), LIMITS, () -> nanos);

    @Test
    void aClientAtExactlyTheLowestSpeedIsAcceptedForAsLongAsItLikes() {
        assertThatNoException().isThrownBy(() -> receive(100, 1, 1_000));
    }

    @Test
    void aSlowerClientIsStoppedAfterTheFirstPeriod() throws IOException {
        receive(99, 1, 9);

        assertThatThrownBy(() -> receive(99, 1, 1)).isInstanceOf(SocketTimeoutException.class);
    }

    @Test
    void aFastBeginningDoesNotPayForASlowEnd() throws IOException {
        receive(1_000_000, 1, 10);

        receive(1, 1, 9);
        assertThatThrownBy(() -> receive(1, 1, 1)).isInstanceOf(SocketTimeoutException.class);
    }

    @Test
    void aShortPauseIsAllowedIfTheRestOfThePeriodMakesUpForIt() {
        assertThatNoException().isThrownBy(() -> {
            receive(1, 4, 1);
            receive(500, 1, 6);
        });
    }

    /** A slow disk or a sleeping computer is not the client's fault. */
    @Test
    void timeThatTheServerNeedsDoesNotCount() {
        assertThatNoException().isThrownBy(() -> {
            for (int piece = 0; piece < 100; piece++) {
                receive(1, 0, 1);
                nanos += Duration.ofMinutes(1).toNanos();
            }
        });
    }

    @Test
    void theEndIsPassedOnAndNeverTooSlow() throws IOException {
        nextPiece = END;
        nextWaitSeconds = 60;

        assertThat(body.doRead(null)).isEqualTo(END);
    }

    /** Spring and Tomcat try again after a failure. */
    @Test
    void afterAFailureTheClientIsNotWaitedForAgain() throws IOException {
        receive(1, 1, 9);
        assertThatThrownBy(() -> receive(1, 1, 1)).isInstanceOf(SocketTimeoutException.class);
        long nanosBefore = nanos;

        assertThatThrownBy(() -> body.doRead(null)).isInstanceOf(SocketTimeoutException.class);

        assertThat(nanos).isEqualTo(nanosBefore);
    }

    private void receive(int bytes, double seconds, int times) throws IOException {
        nextPiece = bytes;
        nextWaitSeconds = seconds;
        for (int i = 0; i < times; i++) {
            assertThat(body.doRead(null)).isEqualTo(bytes);
        }
    }

    private final class Client implements InputBuffer {

        @Override
        public int doRead(ApplicationBufferHandler handler) {
            nanos += (long) (nextWaitSeconds * 1_000_000_000);
            return nextPiece;
        }

        @Override
        public int available() {
            return 0;
        }
    }
}
