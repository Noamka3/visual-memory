package dev.visualmemory.video.domain;

import dev.visualmemory.folder.domain.FolderId;
import java.util.Objects;

/**
 * Which videos a listing shows.
 *
 * @param folderId    the folder, only for {@link Scope#ONE_FOLDER}; otherwise {@code null}
 * @param titleSearch shows only the videos whose title contains this text; {@code null} shows any title
 */
public record VideoFilter(Scope scope, FolderId folderId, TitleSearch titleSearch) {

    public enum Scope { ALL, NO_FOLDER, ONE_FOLDER }

    public VideoFilter {
        Objects.requireNonNull(scope, "scope is required");
        if ((scope == Scope.ONE_FOLDER) != (folderId != null)) {
            throw new IllegalArgumentException("a folder id belongs to the scope of one folder, and only to it");
        }
    }

    public static VideoFilter all() {
        return new VideoFilter(Scope.ALL, null, null);
    }

    public static VideoFilter inNoFolder() {
        return new VideoFilter(Scope.NO_FOLDER, null, null);
    }

    /** The videos directly in this folder; for a course, not those in its folders. */
    public static VideoFilter in(FolderId folderId) {
        return new VideoFilter(Scope.ONE_FOLDER, folderId, null);
    }

    public VideoFilter withTitleContaining(TitleSearch search) {
        return new VideoFilter(scope, folderId, search);
    }
}
