package dev.visualmemory.video.api;

/**
 * A well-formed byte range that selects nothing of the file. Carries the file's size for the
 * {@code Content-Range: bytes *}{@code /size} header of the {@code 416} response.
 */
public class RangeNotSatisfiableException extends RuntimeException {

    private final long sizeBytes;

    public RangeNotSatisfiableException(long sizeBytes) {
        super("the requested range is not satisfiable");
        this.sizeBytes = sizeBytes;
    }

    public long sizeBytes() {
        return sizeBytes;
    }
}
