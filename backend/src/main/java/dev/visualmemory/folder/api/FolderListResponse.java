package dev.visualmemory.folder.api;

import dev.visualmemory.folder.domain.ListedFolder;
import java.util.List;

/** Every course and folder, by name. */
public record FolderListResponse(List<Item> items) {

    /** @param videoCount the videos directly in this folder */
    public record Item(String folderId, String name, String parentId, long videoCount) {

        static Item from(ListedFolder listed) {
            FolderResponse folder = FolderResponse.from(listed.folder());
            return new Item(folder.folderId(), folder.name(), folder.parentId(), listed.videoCount());
        }

        /** Never shows the name: it is user text and must not reach a log line. */
        @Override
        public String toString() {
            return "Item[folderId=" + folderId + "]";
        }
    }

    static FolderListResponse from(List<ListedFolder> folders) {
        return new FolderListResponse(folders.stream().map(Item::from).toList());
    }
}
