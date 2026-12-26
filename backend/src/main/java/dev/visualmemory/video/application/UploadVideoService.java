package dev.visualmemory.video.application;

import dev.visualmemory.folder.domain.Folder;
import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoStatus;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Uploads a video: validates it, stores the file, then saves the video (UPLOADED) and its
 * ingestion job (PENDING) in one new database transaction. It only orchestrates; the rules live in
 * its collaborators. Flow and failure table: ARCHITECTURE §10.4.
 *
 * <ol>
 *   <li>Refuses to run inside an existing transaction, before reading any input.</li>
 *   <li>Validates and stores the file with no transaction and no database connection held.</li>
 *   <li>Saves the number of bytes actually stored, never a size the client declared.</li>
 *   <li>Writes both rows in a new transaction and returns only after its commit returned.</li>
 * </ol>
 *
 * <p>Not atomic: the file and the database share no transaction. The guarantee is that the file
 * is deleted only when this upload stored it and nothing of it can be committed; whenever that is
 * not proven, the file is kept (an orphan file is better than a row pointing to a deleted file).
 * Nothing is retried or cleaned up automatically.
 *
 * <p>Failures are rethrown unchanged, except an unknown commit outcome
 * ({@link VideoUploadOutcomeUnknownException}). Logs name only the video id or storage key and
 * exception classes, never exception messages, which may contain database values or paths. The
 * caller owns {@code content} and closes it.
 */
public class UploadVideoService {

    private static final Logger log = LoggerFactory.getLogger(UploadVideoService.class);

    /** PROPAGATION_REQUIRED, read-write; the guard in {@link #upload} makes it always a new transaction. */
    private static final TransactionDefinition NEW_READ_WRITE_TRANSACTION = TransactionDefinition.withDefaults();

    private final VideoUploadValidator validator;
    private final VideoFileStorage storage;
    private final VideoRepository videos;
    private final IngestionJobRepository jobs;
    private final FolderRepository folders;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;
    private final long maxUploadBytes;

    public UploadVideoService(
            VideoUploadValidator validator,
            VideoFileStorage storage,
            VideoRepository videos,
            IngestionJobRepository jobs,
            FolderRepository folders,
            PlatformTransactionManager transactionManager,
            Clock clock,
            long maxUploadBytes) {
        this.validator = Objects.requireNonNull(validator, "validator is required");
        this.storage = Objects.requireNonNull(storage, "storage is required");
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.jobs = Objects.requireNonNull(jobs, "job repository is required");
        this.folders = Objects.requireNonNull(folders, "folder repository is required");
        this.transactionManager = Objects.requireNonNull(transactionManager, "transaction manager is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
        if (maxUploadBytes < 1) {
            throw new IllegalArgumentException("max upload size must be at least 1 byte");
        }
        this.maxUploadBytes = maxUploadBytes;
    }

    /**
     * Uploads one video and returns its ids once both rows are committed.
     *
     * @param folderId where to put the video, or {@code null}. If that folder does not exist when the
     *                 file has arrived, the video is saved in no folder; the result says which one it got
     * @throws IllegalStateException               if called inside an active transaction
     * @throws VideoUploadRejectedException        if the title, content type or content is invalid
     * @throws VideoFileTooLargeException          if the content is larger than the upload limit
     * @throws VideoUploadReadException            if reading {@code content} failed
     * @throws VideoStorageException               if the file could not be stored
     * @throws VideoUploadOutcomeUnknownException  if the commit failed and its outcome is unknown
     */
    public UploadedVideo upload(
            String title, String declaredContentType, InputStream content, FolderId folderId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("upload must not run inside an existing transaction");
        }
        ValidatedVideoUpload upload = validator.validate(title, declaredContentType, content);
        VideoId videoId = VideoId.newId();
        JobId jobId = JobId.newId();
        StorageKey key = StorageKey.forVideo(videoId, upload.format());

        long storedBytes = storage.store(key, upload.content(), maxUploadBytes);
        WrittenVideo written = beginAndWriteRows(key, upload, videoId, jobId, storedBytes, folderId);
        commit(written.transaction(), videoId);
        return new UploadedVideo(videoId, jobId, VideoStatus.UPLOADED, written.video().folderId());
    }

    /**
     * Begins a new transaction, writes both rows (each repository call flushes) and returns the
     * transaction ready to commit. The two catch blocks differ on purpose: a failure before the
     * transaction began ran no SQL, so the file is deleted; a failure inside it is rolled back first,
     * and the file is deleted only if the rollback succeeded. COMMIT is never sent here.
     */
    private WrittenVideo beginAndWriteRows(
            StorageKey key, ValidatedVideoUpload upload, VideoId videoId, JobId jobId, long storedBytes,
            FolderId folderId) {
        Video video;
        IngestionJob job;
        TransactionStatus transaction;
        try {
            Instant now = Instant.now(clock);
            video = Video.uploaded(videoId, upload.title(), upload.format(), storedBytes, now);
            job = IngestionJob.pendingFor(jobId, videoId, now);
            transaction = transactionManager.getTransaction(NEW_READ_WRITE_TRANSACTION);
        } catch (RuntimeException | Error failure) {
            deleteStoredFile(key, failure);
            throw failure;
        }
        try {
            requireNewTransaction(transaction);
            Video placedVideo = video.inFolder(existingOrNone(folderId));
            videos.add(placedVideo);
            jobs.add(job);
            requireNotRollbackOnly(transaction);
            return new WrittenVideo(transaction, placedVideo);
        } catch (RuntimeException | Error failure) {
            rollbackThenDeleteStoredFile(transaction, key, failure);
            throw failure;
        }
    }

    /** The rows are written, but their transaction is not committed yet. */
    private record WrittenVideo(TransactionStatus transaction, Video video) {
    }

    /**
     * The chosen folder may have been deleted while a long upload was running. The video is then
     * saved in no folder, rather than thrown away. The lock keeps the folder until the commit.
     */
    private FolderId existingOrNone(FolderId folderId) {
        if (folderId == null) {
            return null;
        }
        return folders.findAndLock(folderId).map(Folder::id).orElse(null);
    }

    /**
     * A joined transaction could still be rolled back by its owner after this service reported
     * success. The guard in {@link #upload} prevents it; this stops before any write if it happens
     * anyway. The rollback that follows completes the status, as Spring requires.
     */
    private static void requireNewTransaction(TransactionStatus transaction) {
        if (!transaction.isNewTransaction()) {
            throw new IllegalStateException("upload must run in its own new transaction");
        }
    }

    /**
     * Spring's commit of a status marked rollback-only locally rolls back without throwing
     * (AbstractPlatformTransactionManager#commit), which would look like success.
     */
    private static void requireNotRollbackOnly(TransactionStatus transaction) {
        if (transaction.isRollbackOnly()) {
            throw new UnexpectedRollbackException("upload transaction was marked rollback-only");
        }
    }

    /**
     * The file is deleted only after a successful rollback. As a precaution, a failed rollback is
     * not taken as proof that nothing will be committed (the state it leaves the connection in is
     * unknown), so the file is then kept, and the rollback failure is added to the original one.
     */
    private void rollbackThenDeleteStoredFile(TransactionStatus transaction, StorageKey key, Throwable failure) {
        try {
            transactionManager.rollback(transaction);
        } catch (RuntimeException | Error rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
            log.warn("Upload failed and its rollback failed with {}; stored file {} kept",
                    rollbackFailure.getClass().getName(), key);
            return;
        }
        deleteStoredFile(key, failure);
    }

    /**
     * Once commit has been called, a failure may come after the data was committed (for example,
     * a lost reply or a failing after-commit callback), so its type proves nothing. The file is
     * kept and no rollback is attempted: Spring's contract is that commit completes the transaction
     * either way. An {@link Error} propagates unchanged, after the same log entry.
     */
    private void commit(TransactionStatus transaction, VideoId videoId) {
        try {
            transactionManager.commit(transaction);
        } catch (RuntimeException failure) {
            logUnknownOutcome(videoId, failure);
            throw new VideoUploadOutcomeUnknownException(videoId, failure);
        } catch (Error failure) {
            logUnknownOutcome(videoId, failure);
            throw failure;
        }
    }

    private static void logUnknownOutcome(VideoId videoId, Throwable failure) {
        log.warn("Upload of video {}: commit failed with {}; outcome unknown, stored file kept",
                videoId.value(), failure.getClass().getName());
    }

    /** Only called when this upload stored the file and nothing of it can be committed. */
    private void deleteStoredFile(StorageKey key, Throwable failure) {
        try {
            storage.delete(key);
        } catch (RuntimeException | Error deleteFailure) {
            failure.addSuppressed(deleteFailure);
            log.error("Upload failed and its stored file {} could not be deleted: {}",
                    key, deleteFailure.getClass().getName());
        }
    }
}
