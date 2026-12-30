package dev.visualmemory.aiservice.infrastructure;

/** The largest body that is accepted for each kind of answer. */
enum BodyLimit {
    JSON(64 * 1024, "64 KiB"),
    /** The same limit as in the ai-service and in its database. */
    THUMBNAIL(1_000_000, "1,000,000 bytes");

    private final int bytes;
    private final String text;

    BodyLimit(int bytes, String text) {
        this.bytes = bytes;
        this.text = text;
    }

    int bytes() {
        return bytes;
    }

    @Override
    public String toString() {
        return text;
    }
}
