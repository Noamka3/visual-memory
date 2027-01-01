package dev.visualmemory.video.infrastructure;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

/** The file {@code .storage-id} in the storage directory. Error messages never name its path. */
final class StorageIdFile {

    static final String NAME = ".storage-id";
    private static final String SETTING = VideoStorageProperties.SETTING;
    /** More than an identifier and a line break, so that a longer content is noticed. */
    private static final int MAX_BYTES = 64;

    private final Path root;

    StorageIdFile(Path root) {
        this.root = root;
    }

    /**
     * Empty if there is no such file.
     *
     * @throws IOException if there is one that cannot be used: this is an error, and not a missing file
     */
    Optional<StorageId> read() throws IOException {
        try (InputStream file = Files.newInputStream(root.resolve(NAME), LinkOption.NOFOLLOW_LINKS)) {
            String content = new String(file.readNBytes(MAX_BYTES), StandardCharsets.US_ASCII).strip();
            UUID id = UUID.fromString(content);
            // Java also reads "1-1-1-1-1" as a UUID.
            if (!id.toString().equals(content)) {
                throw new IllegalArgumentException("not in the form of a UUID");
            }
            return Optional.of(new StorageId(id));
        } catch (NoSuchFileException ex) {
            return Optional.empty();
        } catch (IllegalArgumentException ex) {
            throw new IOException("the file '" + NAME + "' holds no identifier", ex);
        }
    }

    /** Written under another name first, so that a crash never leaves half an identifier. */
    StorageId create() {
        StorageId id = new StorageId(UUID.randomUUID());
        Path unfinished = root.resolve(NAME + ".new");
        try {
            try (FileChannel file = FileChannel.open(unfinished, CREATE, WRITE, TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS)) {
                file.write(ByteBuffer.wrap(id.value().toString().getBytes(StandardCharsets.US_ASCII)));
                file.force(true);
            }
            Files.move(unfinished, root.resolve(NAME), ATOMIC_MOVE);
            StorageDirectories.force(root);
            return id;
        } catch (IOException ex) {
            throw new IllegalStateException(SETTING + " must be a writable directory.", ex);
        }
    }
}
