package dev.visualmemory.shared.config;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.function.LongSupplier;
import org.apache.coyote.InputBuffer;
import org.apache.tomcat.util.net.ApplicationBufferHandler;

/**
 * The body of one request, which fails if the client sends it too slowly.
 *
 * <p>Only the time spent waiting for the client counts, not the time that the server needs to write to the
 * disk. And each period is judged by itself: with the average since the beginning, a client could send much
 * quickly and then almost nothing for hours.
 */
final class WatchedBody implements InputBuffer {

    private static final double NANOS_PER_SECOND = 1_000_000_000;

    private final InputBuffer body;
    private final double periodSeconds;
    private final long minBytesPerSecond;
    private final LongSupplier nanoClock;

    private long waitedNanos;
    private long receivedBytes;
    private IOException failure;

    WatchedBody(InputBuffer body, SlowRequestProperties limits, LongSupplier nanoClock) {
        this.body = body;
        this.periodSeconds = limits.period().toMillis() / 1000.0;
        this.minBytesPerSecond = limits.minBytesPerSecond().toBytes();
        this.nanoClock = nanoClock;
    }

    @Override
    public int doRead(ApplicationBufferHandler handler) throws IOException {
        if (failure != null) {
            // Spring and Tomcat ask again after a failure. Each time would take as long as the first.
            throw failure;
        }
        try {
            return readAndCheck(handler);
        } catch (IOException ex) {
            failure = ex;
            throw ex;
        }
    }

    private int readAndCheck(ApplicationBufferHandler handler) throws IOException {
        long startedWaiting = nanoClock.getAsLong();
        int bytes = body.doRead(handler);
        waitedNanos += nanoClock.getAsLong() - startedWaiting;
        boolean isAtTheEnd = bytes < 0;
        if (!isAtTheEnd) {
            receivedBytes += bytes;
            checkSpeedAfterEachPeriod();
        }
        return bytes;
    }

    private void checkSpeedAfterEachPeriod() throws SocketTimeoutException {
        double waitedSeconds = waitedNanos / NANOS_PER_SECOND;
        if (waitedSeconds < periodSeconds) {
            return;
        }
        if (receivedBytes < minBytesPerSecond * waitedSeconds) {
            // The same type as for Tomcat's own limit of a pause, so both are answered in the same way.
            throw new SocketTimeoutException("the client sends the request too slowly");
        }
        waitedNanos = 0;
        receivedBytes = 0;
    }

    @Override
    public int available() {
        return body.available();
    }
}
