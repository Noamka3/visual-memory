package dev.visualmemory.folder.application;

import dev.visualmemory.folder.domain.Folder;
import dev.visualmemory.folder.domain.FolderContents;
import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderName;
import dev.visualmemory.folder.domain.FolderNotFoundException;
import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.folder.domain.ListedFolder;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates, lists, renames and deletes courses and folders.
 *
 * <p>Every change first locks the folder it depends on, so what was checked is still true when the
 * change is made: a parent cannot disappear, and a folder found empty cannot receive a video before
 * it is deleted.
 */
public class FolderService {

    private final FolderRepository folders;
    private final TransactionTemplate transaction;
    private final Clock clock;

    public FolderService(FolderRepository folders, PlatformTransactionManager transactionManager, Clock clock) {
        this.folders = Objects.requireNonNull(folders, "folder repository is required");
        this.transaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transaction manager is required"));
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    public List<ListedFolder> list() {
        return folders.findAll();
    }

    public Folder createCourse(FolderName name) {
        Folder course = Folder.newCourse(name, Instant.now(clock));
        transaction.executeWithoutResult(status -> folders.add(course));
        return course;
    }

    public Folder createFolder(FolderName name, FolderId courseId) {
        return transaction.execute(status -> {
            Folder course = lockExisting(courseId);
            Folder folder = course.newFolderInside(name, Instant.now(clock));
            folders.add(folder);
            return folder;
        });
    }

    public Folder rename(FolderId id, FolderName name) {
        return transaction.execute(status -> {
            Folder folder = lockExisting(id);
            folders.rename(id, name);
            return new Folder(id, name, folder.parentId(), folder.createdAt());
        });
    }

    /** @throws FolderNotEmptyException if it contains videos or folders; nothing is deleted then */
    public void deleteIfEmpty(FolderId id) {
        transaction.executeWithoutResult(status -> {
            lockExisting(id);
            FolderContents contents = folders.contentsOf(id);
            if (!contents.isEmpty()) {
                throw new FolderNotEmptyException(contents);
            }
            folders.delete(id);
        });
    }

    /** Deletes a folder and the folders in it. Their videos stay, in no folder. */
    public void deleteWithContents(FolderId id) {
        transaction.executeWithoutResult(status -> {
            lockExisting(id);
            folders.delete(id);
        });
    }

    private Folder lockExisting(FolderId id) {
        return folders.findAndLock(id).orElseThrow(FolderNotFoundException::new);
    }
}
