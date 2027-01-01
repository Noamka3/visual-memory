package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.UnattachedFiles;
import dev.visualmemory.video.domain.StorageKey;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The notes in {@code core.unattached_files}. Every statement names the state that it expects, so
 * PostgreSQL's lock on the row decides if two of them meet.
 */
@Repository
@Transactional
class JdbcUnattachedFiles implements UnattachedFiles {

    private static final String ADD =
            "insert into unattached_files (storage_key, storage_id, state) values (:key, :storageId, :state)";
    private static final String GIVE_UP =
            "update unattached_files set state = 'TO_DELETE' where storage_key = :key and state = 'UPLOADING'";
    private static final String REMOVE =
            "delete from unattached_files where storage_key = :key and state = :state";
    /** The rules never let a video keep such a note. The database is asked all the same, before a file goes. */
    private static final String IS_TO_BE_DELETED = """
            select exists (select from unattached_files where storage_key = :key and state = 'TO_DELETE')
               and not exists (select from videos where storage_key = :key)
            """;
    private static final String FIND_ALL = "select storage_key from unattached_files order by created_at, storage_key";
    /** After a crash, PostgreSQL may still be committing an upload, and holds its note until then. */
    private static final String WAIT_FOR_AN_OLD_COMMIT = "set local lock_timeout = '5s'";

    private static final String UPLOADING = "UPLOADING";
    private static final String TO_DELETE = "TO_DELETE";

    private final JdbcClient jdbc;
    private final StorageId storageId;

    JdbcUnattachedFiles(JdbcClient jdbc, StorageId storageId) {
        this.jdbc = jdbc;
        this.storageId = storageId;
    }

    @Override
    public void addUpload(StorageKey key) {
        add(key, UPLOADING);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean completeUpload(StorageKey key) {
        return remove(key, UPLOADING);
    }

    @Override
    public void giveUpUpload(StorageKey key) {
        jdbc.sql(WAIT_FOR_AN_OLD_COMMIT).update();
        jdbc.sql(GIVE_UP).param("key", key.value()).update();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void addDeletion(StorageKey key) {
        add(key, TO_DELETE);
    }

    /** Never inside another transaction: that one could still be rolled back. */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public boolean isToBeDeleted(StorageKey key) {
        return jdbc.sql(IS_TO_BE_DELETED).param("key", key.value()).query(Boolean.class).single();
    }

    @Override
    public void removeDeletion(StorageKey key) {
        remove(key, TO_DELETE);
    }

    @Override
    @Transactional(readOnly = true)
    public List<StorageKey> findAll() {
        return jdbc.sql(FIND_ALL).query(String.class).stream().map(StorageKey::new).toList();
    }

    private void add(StorageKey key, String state) {
        jdbc.sql(ADD).param("key", key.value()).param("storageId", storageId.value()).param("state", state).update();
    }

    private boolean remove(StorageKey key, String state) {
        return jdbc.sql(REMOVE).param("key", key.value()).param("state", state).update() == 1;
    }
}
