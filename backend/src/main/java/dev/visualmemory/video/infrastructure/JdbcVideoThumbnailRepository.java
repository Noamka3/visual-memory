package dev.visualmemory.video.infrastructure;

import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.application.VideoThumbnailRepository;
import dev.visualmemory.video.domain.VideoId;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores the pictures in {@code core.video_thumbnails}, with plain SQL: replacing a row in one statement
 * is PostgreSQL's own syntax. It takes part in the same transactions as the JPA repositories.
 */
@Repository
class JdbcVideoThumbnailRepository implements VideoThumbnailRepository {

    private static final String FIND_SOURCE_JOB = "select job_id from video_thumbnails where video_id = :videoId";
    private static final String SAVE = """
            insert into video_thumbnails (video_id, job_id, jpeg)
            values (:videoId, :jobId, :jpeg)
            on conflict (video_id) do update set job_id = excluded.job_id, jpeg = excluded.jpeg
            """;
    private static final String DELETE = "delete from video_thumbnails where video_id = :videoId";

    private final JdbcClient jdbc;

    JdbcVideoThumbnailRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<JobId> findSourceJob(VideoId videoId) {
        return jdbc.sql(FIND_SOURCE_JOB)
                .param("videoId", videoId.value())
                .query(UUID.class)
                .optional()
                .map(JobId::new);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void save(VideoId videoId, JobId sourceJob, byte[] jpeg) {
        jdbc.sql(SAVE)
                .param("videoId", videoId.value())
                .param("jobId", sourceJob.value())
                .param("jpeg", jpeg)
                .update();
    }

    @Override
    public void deleteForVideo(VideoId videoId) {
        jdbc.sql(DELETE).param("videoId", videoId.value()).update();
    }
}
