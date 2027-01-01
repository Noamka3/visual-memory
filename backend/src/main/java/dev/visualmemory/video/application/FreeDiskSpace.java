package dev.visualmemory.video.application;

/** How much space is free on the disk that receives uploads. */
@FunctionalInterface
public interface FreeDiskSpace {

    /** @throws VideoStorageException if the disk cannot be asked */
    long bytes();
}
