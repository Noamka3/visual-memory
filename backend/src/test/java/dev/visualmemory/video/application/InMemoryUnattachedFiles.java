package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.StorageKey;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The notes without a database, with the same rules as {@link UnattachedFiles}. */
class InMemoryUnattachedFiles implements UnattachedFiles {

    enum State { UPLOADING, TO_DELETE }

    final Map<StorageKey, State> notes = new LinkedHashMap<>();
    /** What {@link #rollBack} brings back. */
    private Map<StorageKey, State> beforeTransaction = Map.of();

    @Override
    public void addUpload(StorageKey key) {
        add(key, State.UPLOADING);
    }

    @Override
    public boolean completeUpload(StorageKey key) {
        return notes.remove(key, State.UPLOADING);
    }

    @Override
    public void giveUpUpload(StorageKey key) {
        notes.replace(key, State.UPLOADING, State.TO_DELETE);
    }

    @Override
    public void addDeletion(StorageKey key) {
        add(key, State.TO_DELETE);
    }

    @Override
    public boolean isToBeDeleted(StorageKey key) {
        return notes.get(key) == State.TO_DELETE;
    }

    @Override
    public void removeDeletion(StorageKey key) {
        notes.remove(key, State.TO_DELETE);
    }

    @Override
    public List<StorageKey> findAll() {
        return List.copyOf(notes.keySet());
    }

    void beginTransaction() {
        beforeTransaction = Map.copyOf(notes);
    }

    void rollBack() {
        notes.clear();
        notes.putAll(beforeTransaction);
    }

    private void add(StorageKey key, State state) {
        if (notes.putIfAbsent(key, state) != null) {
            throw new IllegalStateException("there is a note already");
        }
    }
}
