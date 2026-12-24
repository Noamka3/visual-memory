package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.web.util.DisconnectedClientHelper;

class StoredBytesTest {

    private static final byte[] FILE = new byte[100];

    static {
        for (int i = 0; i < FILE.length; i++) {
            FILE[i] = (byte) (i + 1);
        }
    }

    @ParameterizedTest
    @CsvSource({"0, 100", "0, 1", "99, 1", "10, 20", "50, 50", "0, 0"})
    void itIsExactlyTheRequestedBytes(int start, int length) throws IOException {
        try (InputStream bytes = StoredBytes.of(new ByteArrayResource(FILE), start, length)) {
            assertThat(bytes.readAllBytes()).isEqualTo(Arrays.copyOfRange(FILE, start, start + length));
            assertThat(bytes.read()).isEqualTo(-1);
            assertThat(bytes.read(new byte[4], 0, 4)).isEqualTo(-1);
        }
    }

    @Test
    void readingByteByByteAndSkippingStayWithinTheBytes() throws IOException {
        try (InputStream bytes = StoredBytes.of(new ByteArrayResource(FILE), 10, 5)) {
            assertThat(bytes.markSupported()).isFalse();
            assertThat(bytes.available()).isEqualTo(5);
            assertThat(bytes.read()).isEqualTo(11);
            assertThat(bytes.read(new byte[0], 0, 0)).isZero();
            assertThat(bytes.skip(100)).isEqualTo(4);
            assertThat(bytes.available()).isZero();
            assertThat(bytes.read()).isEqualTo(-1);
            assertThat(bytes.read(new byte[0], 0, 0)).as("a zero-length read after the last byte").isEqualTo(-1);
        }
    }

    /** The stream of a file on disk moves backwards for a negative count; this one skips nothing. */
    @Test
    void aNegativeSkipSkipsNothing(@TempDir Path directory) throws IOException {
        Path file = Files.write(directory.resolve("video"), FILE);
        try (InputStream bytes = StoredBytes.of(new FileSystemResource(file), 10, 5)) {
            assertThat(bytes.read()).isEqualTo(11);
            assertThat(bytes.skip(-3)).isZero();
            assertThat(bytes.readAllBytes()).isEqualTo(Arrays.copyOfRange(FILE, 11, 15));
        }
    }

    @Test
    void aByteAbove127IsNotMistakenForTheEnd() throws IOException {
        try (InputStream bytes = StoredBytes.of(new ByteArrayResource(new byte[] {(byte) 0xff}), 0, 1)) {
            assertThat(bytes.read()).isEqualTo(255);
        }
    }

    @Test
    void aFileThatGrewIsNotSentPastThePromisedLength(@TempDir Path directory) throws IOException {
        Path file = Files.write(directory.resolve("video"), FILE);
        try (InputStream bytes = StoredBytes.of(new FileSystemResource(file), 0, 40)) {
            Files.write(file, new byte[500]);
            assertThat(bytes.readAllBytes()).hasSize(40);
        }
    }

    @Test
    void aFileThatEndsBeforeThePromisedLengthIsAFailureNotAShortBody() throws IOException {
        try (InputStream bytes = StoredBytes.of(new ByteArrayResource(FILE), 90, 20)) {
            assertThat(bytes.readNBytes(10)).hasSize(10);
            assertThatThrownBy(bytes::read).satisfies(StoredBytesTest::isAStorageFailure);
            assertThatThrownBy(() -> bytes.read(new byte[8], 0, 8)).satisfies(StoredBytesTest::isAStorageFailure);
        }
    }

    @Test
    void aFileShorterThanTheStartIsAFailureAndIsClosed() {
        AtomicBoolean closed = new AtomicBoolean();
        Resource file = resource(() -> new ByteArrayInputStream(FILE) {
            @Override
            public void close() {
                closed.set(true);
            }
        });

        assertThatThrownBy(() -> StoredBytes.of(file, 101, 1)).satisfies(StoredBytesTest::isAStorageFailure);
        assertThat(closed).isTrue();
    }

    /** Spring would answer a FileNotFoundException with an empty, successful body. */
    @Test
    void aFileThatIsGoneIsNeverReportedAsFileNotFound() {
        Resource gone = resource(() -> {
            throw new FileNotFoundException("gone");
        });

        assertThatThrownBy(() -> StoredBytes.of(gone, 0, 1)).satisfies(StoredBytesTest::isAStorageFailure);
    }

    @Test
    void aMissingFileOnDiskIsAStorageFailureToo(@TempDir Path directory) {
        assertThatThrownBy(() -> StoredBytes.of(new FileSystemResource(directory.resolve("missing")), 0, 1))
                .satisfies(StoredBytesTest::isAStorageFailure);
    }

    /**
     * Neither of the two types that the framework would misread: "file not found" is answered with
     * an empty success, and an end-of-file is taken for a client that disconnected.
     */
    private static void isAStorageFailure(Throwable failure) {
        assertThat(failure).isInstanceOf(StoredFileReadException.class)
                .isNotInstanceOf(FileNotFoundException.class).isNotInstanceOf(EOFException.class);
        assertThat(DisconnectedClientHelper.isClientDisconnectedException(failure)).isFalse();
        assertThat(failure.getMessage()).doesNotContain("/");
    }

    /** A storage error whose text happens to read like a network error must stay a storage error. */
    @Test
    void aReadErrorIsAStorageFailureWhateverItsMessage() throws IOException {
        Resource failing = resource(() -> new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("Broken pipe");
            }
        });

        try (InputStream bytes = StoredBytes.of(failing, 0, 10)) {
            assertThatThrownBy(bytes::read).isInstanceOf(StoredFileReadException.class)
                    .hasMessage("the stored file could not be read").hasCauseInstanceOf(IOException.class);
        }
    }

    @Test
    void aSkipOrAvailableErrorIsAStorageFailureToo() throws IOException {
        Resource failing = resource(() -> new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("disk error");
            }

            @Override
            public long skip(long count) throws IOException {
                throw new IOException("disk error");
            }

            @Override
            public int available() throws IOException {
                throw new IOException("disk error");
            }
        });

        try (InputStream bytes = StoredBytes.of(failing, 0, 10)) {
            assertThatThrownBy(() -> bytes.skip(1)).satisfies(StoredBytesTest::isAStorageFailure);
            assertThatThrownBy(bytes::available).satisfies(StoredBytesTest::isAStorageFailure);
        }
    }

    private interface Opening {
        InputStream open() throws IOException;
    }

    private static Resource resource(Opening opening) {
        return new AbstractResource() {
            @Override
            public String getDescription() {
                return "test resource";
            }

            @Override
            public InputStream getInputStream() throws IOException {
                return opening.open();
            }
        };
    }
}
