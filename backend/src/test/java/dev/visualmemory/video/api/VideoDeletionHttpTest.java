package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.application.VideoFileStorage;
import dev.visualmemory.video.application.VideoStorageException;
import dev.visualmemory.video.application.VideoThumbnailRepository;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Deleting a video over real HTTP, down to an isolated PostgreSQL and a real file. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class VideoDeletionHttpTest {

    private static final byte[] SMALLEST_JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xFF, (byte) 0xD9};
    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07Z");

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private VideoRepository videos;

    @Autowired
    private IngestionJobRepository jobs;

    @Autowired
    private VideoThumbnailRepository thumbnails;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private VideoFileStorage storage;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    @AfterEach
    void emptyTables() {
        jdbc.update("delete from video_thumbnails");
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
    }

    @Test
    void deletesTheVideoItsPictureItsJobsAndItsFileAndNothingElse() throws Exception {
        Video deleted = savedVideo();
        Video other = savedVideo();

        HttpResponse<String> response = delete(deleted.id().value().toString());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
        assertThat(videos.findById(deleted.id())).isEmpty();
        assertThat(jobs.findLatestForVideo(deleted.id())).isEmpty();
        assertThat(thumbnails.findSourceJob(deleted.id())).isEmpty();
        assertThatThrownBy(() -> storage.open(deleted.storageKey())).isInstanceOf(VideoStorageException.class);
        assertThat(jdbc.queryForObject("select count(*) from unattached_files", Long.class)).isZero();
        assertThat(videos.findById(other.id())).isPresent();
        assertThat(jobs.findLatestForVideo(other.id())).isPresent();
        assertThat(thumbnails.findSourceJob(other.id())).isPresent();
        assertThat(storage.open(other.storageKey()).exists()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUBMITTED", "PROCESSING"})
    void refusesWhileTheVideoIsProcessed(String jobStatus) throws Exception {
        Video video = savedVideo();
        jdbc.update("update ingestion_jobs set status = ?, submitted_at = created_at", jobStatus);

        assertProblem(delete(video.id().value().toString()), 409, "VIDEO_IN_PROCESSING");

        assertThat(videos.findById(video.id())).isPresent();
        assertThat(thumbnails.findSourceJob(video.id())).isPresent();
        assertThat(jobs.findLatestForVideo(video.id())).isPresent();
        assertThat(storage.open(video.storageKey()).exists()).isTrue();
    }

    @Test
    void refusesAVideoThatDoesNotExistOrIsAlreadyDeleted() throws Exception {
        String id = savedVideo().id().value().toString();
        delete(id);

        assertProblem(delete(id), 404, "VIDEO_NOT_FOUND");
        assertProblem(delete("abc"), 400, "INVALID_VIDEO_ID");
        assertProblem(delete(id + "?force=true"), 400, "UNEXPECTED_PARAMETER");
    }

    private Video savedVideo() {
        byte[] content = {1, 2, 3};
        Video video = Video.uploaded(
                VideoId.newId(), new VideoTitle("Lecture"), VideoFormat.MP4, content.length, NOW);
        storage.store(video.storageKey(), new ByteArrayInputStream(content), content.length);
        videos.add(video);
        JobId jobId = JobId.newId();
        jobs.add(IngestionJob.pendingFor(jobId, video.id(), NOW));
        transaction.executeWithoutResult(status -> thumbnails.save(video.id(), jobId, SMALLEST_JPEG));
        return video;
    }

    private HttpResponse<String> delete(String idAndQuery) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + port + "/api/v1/videos/" + idAndQuery);
        return http.send(HttpRequest.newBuilder(uri).DELETE().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains("\"code\":\"" + code + "\"");
    }
}
