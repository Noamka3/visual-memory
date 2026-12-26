package dev.visualmemory.video.infrastructure;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.TypedQuery;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link VideoRepository} on JPA, through the {@link EntityManager} directly.
 *
 * <p>Why not a Spring Data {@code JpaRepository}: its {@code save} treats an entity whose id is
 * already set (our ids are generated before insert) as existing and calls {@code merge}, which
 * would silently overwrite a row with the same id. {@link #add} calls {@code persist}, so a
 * duplicate id fails instead.
 *
 * <p>Transactions:
 * <ul>
 *   <li>Every method joins the caller's transaction or, without one, runs in its own
 *       ({@code REQUIRED}). So a service can add a video and its job in one transaction, and each
 *       method also works on its own.</li>
 *   <li>{@link #add} flushes, so a constraint violation surfaces inside the transaction, as an
 *       exception from {@code add} itself, not at commit time.</li>
 *   <li>Any exception thrown by a method marks the caller's transaction rollback-only: the caller
 *       cannot catch it and carry on, and the transaction is a known rollback.</li>
 *   <li>{@link #add} needs a read-write transaction. Called inside a read-only one, it fails
 *       loudly: the explicit flush sends the insert and PostgreSQL refuses it. Without the flush,
 *       Hibernate would silently skip the insert there.</li>
 * </ul>
 *
 * <p>{@link Repository} turns JPA and database errors into Spring's {@code DataAccessException}
 * hierarchy, e.g. {@code DataIntegrityViolationException} for a duplicate id.
 */
@Repository
@Transactional(readOnly = true)
class JpaVideoRepository implements VideoRepository {

    private static final String NEWEST_FIRST =
            " order by v.createdAt desc, v.id asc";
    private static final String SELECT = "select v from VideoJpaEntity v";
    private static final String COUNT = "select count(v) from VideoJpaEntity v";
    private static final String MOVE = "update VideoJpaEntity v set v.folderId = :folderId where v.id = :id";
    private static final String RENAME = "update VideoJpaEntity v set v.title = :title where v.id = :id";
    private static final String DELETE = "delete from VideoJpaEntity v where v.id = :id";
    /** {@code locate} compares plain text. With {@code like}, a user's % and _ would be wildcards. */
    private static final String TITLE_CONTAINS = "locate(lower(:titleSearch), lower(v.title)) > 0";
    private static final String BY_ID = "select v from VideoJpaEntity v where v.id = :id";

    private final EntityManager entityManager;

    JpaVideoRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    @Transactional
    public void add(Video video) {
        entityManager.persist(VideoMapper.toEntity(video));
        entityManager.flush();
    }

    /**
     * A query, not {@code EntityManager.find}: when the statement fails inside a transaction,
     * Hibernate's {@code find} logs the error and returns {@code null} (its handling of
     * HHH-12472), so a lost connection would be reported as "no such video".
     *
     * <p>A list, not {@code getResultStream()}: in Hibernate 7.4 that stream reads from an open
     * scroll. This chain would not close the stream, so the query's JDBC statement would stay open
     * until the transaction ends.
     */
    @Override
    public Optional<Video> findById(VideoId id) {
        return entityManager.createQuery(BY_ID, VideoJpaEntity.class)
                .setParameter("id", id.value())
                .getResultList()
                .stream()
                .findFirst()
                .map(VideoMapper::toDomain);
    }

    @Override
    @Transactional
    public Optional<Video> findAndLock(VideoId id) {
        return entityManager.createQuery(BY_ID, VideoJpaEntity.class)
                .setParameter("id", id.value())
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList()
                .stream()
                .findFirst()
                .map(VideoMapper::toDomain);
    }

    @Override
    public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must not be negative");
        }
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_PAGE_SIZE);
        }
        return filtered(SELECT + where(filter) + NEWEST_FIRST, VideoJpaEntity.class, filter)
                .setFirstResult(offset)
                .setMaxResults(limit)
                .getResultList()
                .stream()
                .map(VideoMapper::toDomain)
                .toList();
    }

    @Override
    public long count(VideoFilter filter) {
        return filtered(COUNT + where(filter), Long.class, filter).getSingleResult();
    }

    @Override
    @Transactional
    public boolean moveTo(VideoId id, FolderId folderId) {
        int movedVideos = entityManager.createQuery(MOVE)
                .setParameter("folderId", folderId == null ? null : folderId.value())
                .setParameter("id", id.value())
                .executeUpdate();
        return movedVideos == 1;
    }

    @Override
    @Transactional
    public boolean rename(VideoId id, VideoTitle title) {
        int renamedVideos = entityManager.createQuery(RENAME)
                .setParameter("title", title.value())
                .setParameter("id", id.value())
                .executeUpdate();
        return renamedVideos == 1;
    }

    @Override
    @Transactional
    public void delete(VideoId id) {
        entityManager.createQuery(DELETE)
                .setParameter("id", id.value())
                .executeUpdate();
    }

    private <R> TypedQuery<R> filtered(String query, Class<R> resultType, VideoFilter filter) {
        TypedQuery<R> typedQuery = entityManager.createQuery(query, resultType);
        if (filter.scope() == VideoFilter.Scope.ONE_FOLDER) {
            typedQuery.setParameter("folderId", filter.folderId().value());
        }
        if (filter.titleSearch() != null) {
            typedQuery.setParameter("titleSearch", filter.titleSearch().text());
        }
        return typedQuery;
    }

    /** Built from fixed texts only; the folder id and the title are always bound parameters. */
    private static String where(VideoFilter filter) {
        List<String> conditions = new ArrayList<>();
        if (filter.scope() == VideoFilter.Scope.NO_FOLDER) {
            conditions.add("v.folderId is null");
        }
        if (filter.scope() == VideoFilter.Scope.ONE_FOLDER) {
            conditions.add("v.folderId = :folderId");
        }
        if (filter.titleSearch() != null) {
            conditions.add(TITLE_CONTAINS);
        }
        return conditions.isEmpty() ? "" : " where " + String.join(" and ", conditions);
    }
}
