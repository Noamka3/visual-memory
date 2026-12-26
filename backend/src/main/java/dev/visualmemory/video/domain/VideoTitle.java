package dev.visualmemory.video.domain;

import dev.visualmemory.shared.domain.UserText;

/**
 * A video title: 1 to 200 characters after trimming spaces, by the rules of {@link UserText}.
 * Matches {@code videos_title_check}.
 *
 * <p>The title is stored as given; trimming is used only to measure it.
 */
public record VideoTitle(String value) {

    public static final int MAX_LENGTH = 200;

    public VideoTitle {
        UserText.requireValid("title", value, MAX_LENGTH);
    }

    /** Never shows the title: it is user text, and printing a domain object must not put it into a log line. */
    @Override
    public String toString() {
        return "VideoTitle[hidden]";
    }
}
