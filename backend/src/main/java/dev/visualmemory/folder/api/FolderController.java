package dev.visualmemory.folder.api;

import dev.visualmemory.folder.application.FolderService;
import dev.visualmemory.folder.domain.Folder;
import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderName;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The folder endpoints (ARCHITECTURE §11.8): list, create, rename and delete.
 *
 * <p>HTTP only: it reads the input strictly ({@link FolderParameters}) and asks
 * {@link FolderService}. Errors become problem details in {@link FolderExceptionHandler}.
 */
@RestController
class FolderController {

    private final FolderService folders;

    FolderController(FolderService folders) {
        this.folders = Objects.requireNonNull(folders, "folder service is required");
    }

    @GetMapping(path = FolderRoutes.FOLDERS, produces = MediaType.APPLICATION_JSON_VALUE)
    FolderListResponse list(HttpServletRequest request) {
        FolderParameters.requireNoParameters(request);
        return FolderListResponse.from(folders.list());
    }

    @PostMapping(path = FolderRoutes.FOLDERS, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<FolderResponse> create(@RequestBody CreateFolderRequest body, HttpServletRequest request) {
        FolderParameters.requireNoParameters(request);
        Folder created = create(body);
        return ResponseEntity.created(FolderRoutes.folder(created.id())).body(FolderResponse.from(created));
    }

    private Folder create(CreateFolderRequest body) {
        FolderName name = FolderParameters.name(body.name());
        if (body.parentId() == null) {
            return folders.createCourse(name);
        }
        return folders.createFolder(name, FolderParameters.id(body.parentId()));
    }

    @PatchMapping(path = FolderRoutes.FOLDER, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    FolderResponse rename(
            @PathVariable("id") String id, @RequestBody RenameFolderRequest body, HttpServletRequest request) {
        FolderParameters.requireNoParameters(request);
        Folder renamed = folders.rename(FolderParameters.id(id), FolderParameters.name(body.name()));
        return FolderResponse.from(renamed);
    }

    @DeleteMapping(FolderRoutes.FOLDER)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable("id") String id, HttpServletRequest request) {
        boolean withContents = FolderParameters.isWithContents(request);
        FolderId folderId = FolderParameters.id(id);
        if (withContents) {
            folders.deleteWithContents(folderId);
        } else {
            folders.deleteIfEmpty(folderId);
        }
    }
}
