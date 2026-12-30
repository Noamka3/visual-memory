package dev.visualmemory.ingestion.infrastructure;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.domain.VideoId;
import jakarta.persistence.EntityManager;
import java.util.Optional;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link IngestionJobRepository} on JPA, through the {@link EntityManager} directly. Same design
 * as {@code JpaVideoRepository}, which explains each point in more detail:
 * <ul>
 *   <li>{@code persist}, never {@code merge}, so a duplicate id fails instead of overwriting.</li>
 *   <li>{@code flush}, so a constraint violation (duplicate id, missing video) is thrown by
 *       {@link #add} itself, inside the transaction.</li>
 *   <li>Methods join the caller's transaction ({@code REQUIRED}); an exception marks it
 *       rollback-only, and {@code add} needs a read-write transaction.</li>
 * </ul>
 */
@Repository
@Transactional(readOnly = true)
class JpaIngestionJobRepository implements IngestionJobRepository {

    /** Newest first, by the number that the database gave each job: the clock of the backend can go back. */
    private static final String LATEST_FOR_VIDEO =
            "select j from IngestionJobJpaEntity j where j.videoId = :videoId order by j.acceptedOrder desc";

    private static final String DELETE_FOR_VIDEO =
            "delete from IngestionJobJpaEntity j where j.videoId = :videoId";

    private final EntityManager entityManager;

    JpaIngestionJobRepository(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    @Transactional
    public void add(IngestionJob job) {
        entityManager.persist(IngestionJobMapper.toEntity(job));
        entityManager.flush();
    }

    @Override
    public Optional<IngestionJob> findLatestForVideo(VideoId videoId) {
        return entityManager.createQuery(LATEST_FOR_VIDEO, IngestionJobJpaEntity.class)
                .setParameter("videoId", videoId.value())
                .setMaxResults(1)
                .getResultList()
                .stream()
                .findFirst()
                .map(IngestionJobMapper::toDomain);
    }

    @Override
    @Transactional
    public void deleteAllForVideo(VideoId videoId) {
        entityManager.createQuery(DELETE_FOR_VIDEO)
                .setParameter("videoId", videoId.value())
                .executeUpdate();
    }
}
