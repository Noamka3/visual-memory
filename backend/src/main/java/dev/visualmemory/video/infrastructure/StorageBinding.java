package dev.visualmemory.video.infrastructure;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes sure at the start that the database and the storage directory belong together (ARCHITECTURE §10.5).
 *
 * <p>With another directory, or while its disk is not connected, every video would seem to have lost its
 * file, new videos would go to the wrong place, and a deletion would find nothing to delete. So the backend
 * does not start then, and no video and no row is changed.
 */
final class StorageBinding {

    private static final Logger log = LoggerFactory.getLogger(StorageBinding.class);
    private static final String SETTING = VideoStorageProperties.SETTING;
    private static final int VIDEOS_TO_LOOK_FOR = 100;
    private static final String WAY_OUT =
            " docs/ARCHITECTURE.md, section 10.5, says what to do in each case.";

    private final Path root;
    private final StorageIdFile file;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    StorageBinding(Path root, JdbcClient jdbc, TransactionTemplate transaction) {
        this.root = root;
        this.file = new StorageIdFile(root);
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    /** @throws IllegalStateException if the directory is not the one of this database */
    StorageId check() {
        Optional<StorageId> ofTheDirectory = readFile();
        return transaction.execute(status -> {
            Optional<StorageId> ofTheDatabase = findInDatabase();
            if (ofTheDatabase.isPresent() && ofTheDatabase.equals(ofTheDirectory)) {
                return ofTheDatabase.get();
            }
            if (ofTheDatabase.isEmpty()) {
                requireThatVideosAreHere();
            } else {
                requireThatNothingRefersToTheOldDirectory(ofTheDirectory);
            }
            // The file first: if the database is not told, the next start finds the file and goes on from here.
            StorageId id = ofTheDirectory.orElseGet(file::create);
            saveInDatabase(id, ofTheDatabase);
            log.info("The database now belongs to this video storage directory");
            return id;
        });
    }

    private Optional<StorageId> readFile() {
        try {
            return file.read();
        } catch (IOException ex) {
            throw new IllegalStateException(SETTING + " has a file '" + StorageIdFile.NAME + "' that cannot be used.", ex);
        }
    }

    private Optional<StorageId> findInDatabase() {
        waitForOtherTransactions();
        return jdbc.sql("select id from video_storage").query(UUID.class).optional().map(StorageId::new);
    }

    /**
     * Locks the table, for two reasons. PostgreSQL may still be committing a deletion of the backend that ran
     * before, and the recovery has to see its note: every new note keeps this lock out until its transaction
     * ends (it refers to the row of this table). And a second backend that starts now has to wait.
     */
    private void waitForOtherTransactions() {
        try {
            jdbc.sql("set local lock_timeout = '10s'").update();
            jdbc.sql("lock table video_storage in exclusive mode").update();
        } catch (DataAccessException ex) {
            throw new IllegalStateException(
                    "The database could not be reserved for the start. It may still be busy with a deletion of an"
                            + " earlier backend: start again in a moment.", ex);
        }
    }

    /**
     * The first start since the identifier exists. If there are videos already, at least one of the newest
     * must have its file here. Otherwise this is probably the wrong directory.
     */
    private void requireThatVideosAreHere() {
        List<String> newest = jdbc.sql("select storage_key from videos order by created_at desc limit :limit")
                .param("limit", VIDEOS_TO_LOOK_FOR)
                .query(String.class)
                .list();
        boolean isOneHere = newest.stream()
                .anyMatch(key -> Files.isRegularFile(root.resolve(key), LinkOption.NOFOLLOW_LINKS));
        if (!newest.isEmpty() && !isOneHere) {
            throw new IllegalStateException(SETTING + " holds none of the videos of this database. Is it the right"
                    + " directory, and is its disk connected?" + WAY_OUT);
        }
    }

    private void requireThatNothingRefersToTheOldDirectory(Optional<StorageId> ofTheDirectory) {
        boolean isInUse = jdbc.sql("select exists (select from videos) or exists (select from unattached_files)")
                .query(Boolean.class)
                .single();
        if (!isInUse) {
            return;
        }
        if (ofTheDirectory.isEmpty()) {
            throw new IllegalStateException(SETTING + " has no file '" + StorageIdFile.NAME + "'. Is it the right"
                    + " directory, and is its disk connected? If the storage was moved, move this hidden file too."
                    + WAY_OUT);
        }
        throw new IllegalStateException(SETTING + " is the storage directory of another database.");
    }

    private void saveInDatabase(StorageId id, Optional<StorageId> old) {
        String sql = old.isEmpty() ? "insert into video_storage (id) values (:id)" : "update video_storage set id = :id";
        jdbc.sql(sql).param("id", id.value()).update();
    }
}
