package dev.visualmemory.video.infrastructure;

import java.util.Objects;
import java.util.UUID;

/** Identifies a storage directory: the same value is in its file {@code .storage-id} and in the database. */
record StorageId(UUID value) {

    StorageId {
        Objects.requireNonNull(value, "storage id is required");
    }
}
