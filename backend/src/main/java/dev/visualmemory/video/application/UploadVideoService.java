package dev.visualmemory.video.application;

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
 * ingestion job (PENDING) in one database transaction. It only orchestrates; validation, storage
 * and persistence are done by its collaborators.
 *
 * <p>Order and transactions (ARCHITECTURE §10.4):
 * <ol>
 *   <li>It refuses to run inside an existing transaction, before reading any input. Joining one
 *       would make its commit a no-op: the caller's transaction could still roll back after this
 *       service had reported success.</li>
 *   <li>Validation and the file write run without a transaction, so no database connection is
 *       held while a large file is received.</li>
 *   <li>The size saved is the number of bytes actually stored, never a size the client declared.</li>
 *   <li>Both rows are written in a new transaction, which is committed explicitly. The result is
 *       returned only after the commit returned.</li>
 * </ol>
 *
 * <p>The file and the database share no transaction, so this is not atomic. What it guarantees:
 * the stored file is deleted only when this upload created it (its {@code store} call returned)
 * and nothing of it can be committed: either no SQL of the upload ran, or its transaction was
 * rolled back successfully, without COMMIT ever being sent. Any failure once
 * the commit has started counts as an unknown outcome, whatever its type, and the file is kept: an
 * orphan file is better than a row pointing to a deleted file. Orphan files are not cleaned up
 * automatically, and nothing is retried.
 *
 * <p>Failures are thrown unchanged, except an unknown commit outcome
 * ({@link VideoUploadOutcomeUnknownException}). When the compensating delete fails, the original
 * failure is still the one thrown, with the delete failure added as suppressed. Logs name only
 * the video id or storage key and exception classes: exception messages may contain database
 * values or paths.
 *
 * <p>Stream ownership: the caller opens and closes {@code content}; this service never closes it.
 */
public class UploadVideoService {

    private static final Logger log = LoggerFactory.getLogger(UploadVideoService.class);

    /** PROPAGATION_REQUIRED, read-write; the guard in {@link #upload} makes it always a new transaction. */
    private static final TransactionDefinition NEW_READ_WRITE_TRANSACTION = TransactionDefinition.withDefaults();

    private final VideoUploadValidator validator;
    private final VideoFileStorage storage;
    private final VideoRepository videos;
    private final IngestionJobRepository jobs;
    private final PlatformTransactionManager transactionManager;
    private final Clock clock;
    private final long maxUploadBytes;

    public UploadVideoService(
            VideoUploadValidator validator,
            VideoFileStorage storage,
            VideoRepository videos,
            IngestionJobRepository jobs,
            PlatformTransactionManager transactionManager,
            Clock clock,
            long maxUploadBytes) {
        this.validator = Objects.requireNonNull(validator, "validator is required");
        this.storage = Objects.requireNonNull(storage, "storage is required");
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.jobs = Objects.requireNonNull(jobs, "job repository is required");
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
     * @throws IllegalStateException               if called inside an active transaction
     * @throws VideoUploadRejectedException        if the title, content type or content is invalid
     * @throws VideoFileTooLargeException          if the content is larger than the upload limit
     * @throws VideoContentReadException           if reading {@code content} failed
     * @throws VideoStorageException               if the file could not be stored
     * @throws VideoUploadOutcomeUnknownException  if the commit failed and its outcome is unknown
     */
    public UploadedVideo upload(String title, String declaredContentType, InputStream content) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("upload must not run inside an existing transaction");
        }
        ValidatedVideoUpload upload = validator.validate(title, declaredContentType, content);
        VideoId videoId = VideoId.newId();
        JobId jobId = JobId.newId();
        StorageKey key = StorageKey.forVideo(videoId, upload.format());

        long storedBytes = storage.store(key, upload.content(), maxUploadBytes);
        TransactionStatus transaction = saveInNewTransaction(key, upload, videoId, jobId, storedBytes);
        commit(transaction, videoId);
        return new UploadedVideo(videoId, jobId, VideoStatus.UPLOADED);
    }

    /**
     * Writes both rows in a new transaction and returns it open, ready to commit. Each repository
     * call flushes, so the SQL has run. Covers every failure between the stored file and the commit:
     * <ul>
     *   <li>before the transaction began (clock, domain objects, begin): no SQL of this upload ran,
     *       so the file is deleted;</li>
     *   <li>inside the transaction: it is rolled back and, once the rollback succeeded, the file is
     *       deleted. COMMIT was never sent.</li>
     * </ul>
     */
    private TransactionStatus saveInNewTransaction(
            StorageKey key, ValidatedVideoUpload upload, VideoId videoId, JobId jobId, long storedBytes) {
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
            videos.add(video);
            jobs.add(job);
            requireNotRollbackOnly(transaction);
            return transaction;
        } catch (RuntimeException | Error failure) {
            rollbackThenDeleteStoredFile(transaction, key, failure);
            throw failure;
        }
    }

    /**
     * Joining a transaction would let the caller roll back after this service reported success.
     * The guard in {@link #upload} prevents it; this check stops before any database write if it
     * happens anyway. The status is then rolled back, which completes it as Spring requires for
     * every status it returns; for a joined transaction that marks the caller's transaction
     * rollback-only and never commits it.
     */
    private static void requireNewTransaction(TransactionStatus transaction) {
        if (!transaction.isNewTransaction()) {
            throw new IllegalStateException("upload must run in its own new transaction");
        }
    }

    /**
     * A commit of a rollback-only transaction rolls back instead; for a locally marked one, Spring
     * does that without throwing (AbstractPlatformTransactionManager#commit), which would look
     * like success. So a rollback-only transaction is never committed here, but rolled back.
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
