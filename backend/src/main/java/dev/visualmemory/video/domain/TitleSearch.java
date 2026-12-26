package dev.visualmemory.video.domain;

import dev.visualmemory.shared.domain.UserText;

/**
 * The text that a listing looks for in the titles. It follows the rules of a title, and the spaces
 * around it are ignored.
 */
public record TitleSearch(String text) {

    public TitleSearch {
        text = UserText.requireValid("title search", text, VideoTitle.MAX_LENGTH);
    }

    /** Never shows the text: it is user text, like a title. */
    @Override
    public String toString() {
        return "TitleSearch[hidden]";
    }
}
