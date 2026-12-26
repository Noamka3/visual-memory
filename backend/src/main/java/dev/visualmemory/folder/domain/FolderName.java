package dev.visualmemory.folder.domain;

import dev.visualmemory.shared.domain.UserText;

/**
 * The name of a course or a folder: 1 to 100 characters, by the rules of {@link UserText}. Matches
 * {@code folders_name_check}.
 *
 * <p>Unlike a video title it is kept without the spaces around it, because names are compared: two
 * folders in the same place may not have the same one.
 */
public record FolderName(String value) {

    public static final int MAX_LENGTH = 100;

    public FolderName {
        value = UserText.requireValid("folder name", value, MAX_LENGTH);
    }

    /** Never shows the name: it is user text, and printing a domain object must not put it into a log line. */
    @Override
    public String toString() {
        return "FolderName[hidden]";
    }
}
