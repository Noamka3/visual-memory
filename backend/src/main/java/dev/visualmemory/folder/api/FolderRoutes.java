package dev.visualmemory.folder.api;

import dev.visualmemory.folder.domain.FolderId;
import java.net.URI;

/** The addresses of the folder endpoints (ARCHITECTURE §11.8). */
final class FolderRoutes {

    static final String FOLDERS = "/api/v1/folders";
    static final String FOLDER = FOLDERS + "/{id}";

    private FolderRoutes() {
    }

    static URI folder(FolderId id) {
        return URI.create(FOLDERS + "/" + id.value());
    }
}
