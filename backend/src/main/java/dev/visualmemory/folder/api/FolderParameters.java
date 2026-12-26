package dev.visualmemory.folder.api;

import static dev.visualmemory.folder.api.InvalidFolderRequestException.Reason.INVALID_FOLDER_ID;
import static dev.visualmemory.folder.api.InvalidFolderRequestException.Reason.INVALID_FOLDER_NAME;
import static dev.visualmemory.folder.api.InvalidFolderRequestException.Reason.UNEXPECTED_PARAMETER;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderName;
import dev.visualmemory.shared.api.StrictRequest;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Reads the folder endpoints' input strictly: what is not exactly the expected form is rejected,
 * never corrected or ignored.
 */
final class FolderParameters {

    private static final String WITH_CONTENTS = "withContents=true";

    private FolderParameters() {
    }

    static FolderId id(String text) {
        return StrictRequest.uuid(text)
                .map(FolderId::new)
                .orElseThrow(() -> new InvalidFolderRequestException(INVALID_FOLDER_ID));
    }

    static FolderName name(String text) {
        if (text == null) {
            throw new InvalidFolderRequestException(INVALID_FOLDER_NAME);
        }
        try {
            return new FolderName(text);
        } catch (IllegalArgumentException invalidName) {
            throw new InvalidFolderRequestException(INVALID_FOLDER_NAME);
        }
    }

    static void requireNoParameters(HttpServletRequest request) {
        if (request.getQueryString() != null || StrictRequest.hasPathParameters(request)) {
            throw new InvalidFolderRequestException(UNEXPECTED_PARAMETER);
        }
    }

    /**
     * Whether the request says {@code ?withContents=true}. Any other parameter is rejected: a
     * mistyped confirmation must not be taken for a missing one, nor the other way round.
     */
    static boolean isWithContents(HttpServletRequest request) {
        if (WITH_CONTENTS.equals(request.getQueryString()) && !StrictRequest.hasPathParameters(request)) {
            return true;
        }
        requireNoParameters(request);
        return false;
    }
}
