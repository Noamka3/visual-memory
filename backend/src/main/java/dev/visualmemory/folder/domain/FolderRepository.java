package dev.visualmemory.folder.domain;

import java.util.List;
import java.util.Optional;

/** Stores courses and folders. */
public interface FolderRepository {

    /** @throws FolderNameTakenException if its place already has a folder with this name */
    void add(Folder folder);

    /** Every course and folder, by name. */
    List<ListedFolder> findAll();

    /**
     * Finds a folder and holds it until the transaction ends: meanwhile nobody can delete it or put
     * a video or a folder into it. Must be called inside a transaction.
     */
    Optional<Folder> findAndLock(FolderId id);

    FolderContents contentsOf(FolderId id);

    /**
     * Gives an existing folder a new name.
     *
     * @throws FolderNameTakenException if its place already has another folder with this name
     */
    void rename(FolderId id, FolderName name);

    /** Deletes a folder and the folders in it. Their videos stay, in no folder. */
    void delete(FolderId id);
}
