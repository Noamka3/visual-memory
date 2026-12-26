package dev.visualmemory.video.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.folder.domain.Folder;
import dev.visualmemory.folder.domain.FolderName;
import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.TitleSearch;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoStatus;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link JpaVideoRepository} against an isolated PostgreSQL with the real migrations: round trip,
 * duplicate ids, paging order and transaction behaviour. Tables are emptied before and after each
 * test, so no rows are left for other test classes sharing the container.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class JpaVideoRepositoryTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00.123456Z");

    @Autowired
    private VideoRepository videos;

    @Autowired
    private FolderRepository folders;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    @AfterEach
    void emptyTables() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        jdbc.update("delete from folders");
    }

    @Test
    void readsBackExactlyTheVideoThatWasAdded() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("Holiday כותרת \uD83C\uDFAC"), VideoFormat.WEBM,
                1_073_741_824L, T0);

        videos.add(video);

        assertThat(videos.findById(video.id())).contains(video);
    }

    @Test
    void readsBackAKnownDurationAndALaterStatus() {
        VideoId id = VideoId.newId();
        Video indexed = new Video(id, new VideoTitle("t"), StorageKey.forVideo(id, VideoFormat.MP4), VideoFormat.MP4,
                10, 123_456L, VideoStatus.INDEXED, T0, null);

        videos.add(indexed);

        assertThat(videos.findById(id)).contains(indexed);
    }

    @Test
    void storesTheExactTextTheSchemaExpects() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, T0);

        videos.add(video);

        var row = jdbc.queryForMap("select content_type, status, storage_key from videos where id = ?",
                video.id().value());
        assertThat(row).containsEntry("content_type", "video/mp4")
                .containsEntry("status", "UPLOADED")
                .containsEntry("storage_key", video.storageKey().value());
    }

    @Test
    void storesTimestampsAtMicrosecondPrecision() {
        Instant withNanos = Instant.parse("2026-01-01T12:00:00.123456789Z");
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, withNanos);

        videos.add(video);

        assertThat(videos.findById(video.id())).map(Video::createdAt).contains(T0);
    }

    @Test
    void storesTheInstantItselfWhateverTheJvmTimeZone() {
        // Read as UTC text in SQL, so the check goes through neither Hibernate nor the JVM time zone.
        // The suite runs on macOS (local zone) and in Linux (UTC); both must store the same instant.
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, T0);

        videos.add(video);

        String storedUtc = jdbc.queryForObject("""
                select to_char(created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')
                from videos where id = ?
                """, String.class, video.id().value());
        assertThat(storedUtc).isEqualTo("2026-01-01T12:00:00.123456Z");
    }

    @Test
    void listsAndCountsOnlyTheVideosTheFilterLetsThrough() {
        Folder course = Folder.newCourse(new FolderName("Algebra"), T0);
        Folder lectures = course.newFolderInside(new FolderName("Lectures"), T0);
        folders.add(course);
        folders.add(lectures);
        Video unfiled = Video.uploaded(VideoId.newId(), new VideoTitle("unfiled"), VideoFormat.MP4, 1, T0);
        Video inCourse = Video.uploaded(VideoId.newId(), new VideoTitle("in course"), VideoFormat.MP4, 1, T0)
                .inFolder(course.id());
        Video inLectures = Video.uploaded(VideoId.newId(), new VideoTitle("in lectures"), VideoFormat.MP4, 1, T0)
                .inFolder(lectures.id());
        videos.add(unfiled);
        videos.add(inCourse);
        videos.add(inLectures);

        assertThat(videos.findNewestFirst(VideoFilter.all(), 0, 10)).containsExactlyInAnyOrder(unfiled, inCourse, inLectures);
        assertThat(videos.findNewestFirst(VideoFilter.inNoFolder(), 0, 10)).containsExactly(unfiled);
        assertThat(videos.findNewestFirst(VideoFilter.in(course.id()), 0, 10)).containsExactly(inCourse);
        assertThat(videos.count(VideoFilter.inNoFolder())).isOne();
        assertThat(videos.count(VideoFilter.in(lectures.id()))).isOne();
        assertThat(videos.count(VideoFilter.all())).isEqualTo(3);
    }

    @Test
    void findsVideosByAPartOfTheirTitleInAnyLetterCase() {
        Folder course = Folder.newCourse(new FolderName("Algebra"), T0);
        folders.add(course);
        Video lecture = Video.uploaded(VideoId.newId(), new VideoTitle("AVL Trees 100%"), VideoFormat.MP4, 1, T0);
        Video inCourse = Video.uploaded(VideoId.newId(), new VideoTitle("More avl trees"), VideoFormat.MP4, 1, T0)
                .inFolder(course.id());
        Video hebrew = Video.uploaded(VideoId.newId(), new VideoTitle("\u05E2\u05E6\u05D9 AVL_1"), VideoFormat.MP4, 1, T0);
        videos.add(lecture);
        videos.add(inCourse);
        videos.add(hebrew);

        assertThat(titleSearch("avl T")).containsExactlyInAnyOrder(lecture, inCourse);
        assertThat(titleSearch("\u05E2\u05E6\u05D9")).containsExactly(hebrew);
        assertThat(titleSearch("%")).as("a percent sign is only a percent sign").containsExactly(lecture);
        assertThat(titleSearch("_")).as("an underscore is only an underscore").containsExactly(hebrew);
        assertThat(titleSearch("heaps")).isEmpty();

        VideoFilter inCourseOnly = VideoFilter.in(course.id()).withTitleContaining(new TitleSearch("avl"));
        assertThat(videos.findNewestFirst(inCourseOnly, 0, 10)).containsExactly(inCourse);
        assertThat(videos.count(inCourseOnly)).isOne();
    }

    private List<Video> titleSearch(String text) {
        return videos.findNewestFirst(VideoFilter.all().withTitleContaining(new TitleSearch(text)), 0, 10);
    }

    @Test
    void movesOnlyTheGivenVideo() {
        Folder course = Folder.newCourse(new FolderName("Algebra"), T0);
        folders.add(course);
        Video moved = Video.uploaded(VideoId.newId(), new VideoTitle("moved"), VideoFormat.MP4, 1, T0);
        Video other = Video.uploaded(VideoId.newId(), new VideoTitle("other"), VideoFormat.MP4, 1, T0);
        videos.add(moved);
        videos.add(other);

        assertThat(videos.moveTo(moved.id(), course.id())).isTrue();
        assertThat(videos.findById(moved.id())).contains(moved.inFolder(course.id()));
        assertThat(videos.findById(other.id())).contains(other);

        assertThat(videos.moveTo(moved.id(), null)).isTrue();
        assertThat(videos.findById(moved.id())).contains(moved);
        assertThat(videos.moveTo(VideoId.newId(), course.id())).isFalse();
    }

    @Test
    void renamesOnlyTheGivenVideo() {
        Video renamed = Video.uploaded(VideoId.newId(), new VideoTitle("before"), VideoFormat.MP4, 10, T0);
        Video other = Video.uploaded(VideoId.newId(), new VideoTitle("other"), VideoFormat.MP4, 10, T0);
        videos.add(renamed);
        videos.add(other);
        VideoTitle newTitle = new VideoTitle("after");

        assertThat(videos.rename(renamed.id(), newTitle)).isTrue();

        Video expected = new Video(renamed.id(), newTitle, renamed.storageKey(), renamed.format(),
                renamed.sizeBytes(), renamed.durationMs(), renamed.status(), renamed.createdAt(), renamed.folderId());
        assertThat(videos.findById(renamed.id())).contains(expected);
        assertThat(videos.findById(other.id())).contains(other);
        assertThat(videos.rename(VideoId.newId(), newTitle)).isFalse();
    }

    @Test
    void findsNothingForAnUnknownId() {
        assertThat(videos.findById(VideoId.newId())).isEmpty();
    }

    @Test
    void aDuplicateIdFailsAndLeavesTheExistingVideoUnchanged() {
        VideoId id = VideoId.newId();
        Video original = Video.uploaded(id, new VideoTitle("original"), VideoFormat.MP4, 10, T0);
        Video impostor = Video.uploaded(id, new VideoTitle("impostor"), VideoFormat.MP4, 99, T0.plusSeconds(1));
        videos.add(original);

        assertThatThrownBy(() -> videos.add(impostor)).isInstanceOf(DataIntegrityViolationException.class);

        assertThat(videos.findById(id)).contains(original);
        assertThat(videos.count(VideoFilter.all())).isOne();
    }

    @Test
    void aDuplicateIdInTheSameTransactionAlsoFails() {
        VideoId id = VideoId.newId();

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            videos.add(Video.uploaded(id, new VideoTitle("first"), VideoFormat.MP4, 10, T0));
            videos.add(Video.uploaded(id, new VideoTitle("second"), VideoFormat.MP4, 10, T0));
        })).isInstanceOf(DataIntegrityViolationException.class);

        assertThat(videos.count(VideoFilter.all())).isZero();
    }

    @Test
    void aConstraintViolationSurfacesFromAddAndMakesTheTransactionARollback() {
        VideoId id = VideoId.newId();
        videos.add(Video.uploaded(id, new VideoTitle("committed"), VideoFormat.MP4, 10, T0));
        Video duplicate = Video.uploaded(id, new VideoTitle("duplicate"), VideoFormat.MP4, 10, T0);

        // add() itself throws, inside the transaction; the transaction can then only roll back.
        assertThatThrownBy(() -> transaction.executeWithoutResult(status ->
                assertThatThrownBy(() -> videos.add(duplicate)).isInstanceOf(DataIntegrityViolationException.class)))
                .isInstanceOf(UnexpectedRollbackException.class);

        assertThat(videos.findById(id)).map(video -> video.title().value()).contains("committed");
    }

    @Test
    void addFailsLoudlyInsideAReadOnlyTransaction() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, T0);
        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);

        assertThatThrownBy(() -> readOnly.executeWithoutResult(status -> videos.add(video)))
                .isInstanceOf(DataAccessException.class)
                .rootCause().hasMessageContaining("cannot execute INSERT in a read-only transaction");

        assertThat(videos.count(VideoFilter.all())).isZero();
    }

    @Test
    void anAddIsRolledBackWithTheCallersTransaction() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, T0);

        transaction.executeWithoutResult(status -> {
            videos.add(video);
            status.setRollbackOnly();
        });

        assertThat(videos.findById(video.id())).isEmpty();
    }

    @Test
    void pagesAreNewestFirstAndStableWhenCreationTimesAreEqual() {
        List<Video> added = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            added.add(addVideoCreatedAt(T0.plusSeconds(i)));
        }
        for (int i = 0; i < 3; i++) {
            added.add(addVideoCreatedAt(T0)); // same creation time: ordered by id
        }
        List<Video> expected = added.stream()
                .sorted(Comparator.comparing(Video::createdAt).reversed()
                        .thenComparing(video -> databaseOrder(video.id())))
                .toList();

        List<Video> pages = new ArrayList<>();
        pages.addAll(videos.findNewestFirst(VideoFilter.all(), 0, 3));
        pages.addAll(videos.findNewestFirst(VideoFilter.all(), 3, 3));
        pages.addAll(videos.findNewestFirst(VideoFilter.all(), 6, 3));

        assertThat(pages).containsExactlyElementsOf(expected);
        assertThat(videos.findNewestFirst(VideoFilter.all(), 7, 3)).isEmpty();
        assertThat(videos.count(VideoFilter.all())).isEqualTo(7);
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1})
    void rejectsANegativeOffset(int offset) {
        // @Repository translates the IllegalArgumentException into Spring's API-usage exception.
        assertThatThrownBy(() -> videos.findNewestFirst(VideoFilter.all(), offset, 10))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseExactlyInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("offset must not be negative");
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, VideoRepository.MAX_PAGE_SIZE + 1, Integer.MAX_VALUE})
    void rejectsALimitOutsideOneToTheMaximumPageSize(int limit) {
        assertThatThrownBy(() -> videos.findNewestFirst(VideoFilter.all(), 0, limit))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseExactlyInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("limit must be between 1 and 100");
    }

    @Test
    void returnsAtMostTheMaximumPageSize() {
        for (int i = 0; i <= VideoRepository.MAX_PAGE_SIZE; i++) {
            addVideoCreatedAt(T0.plusMillis(i));
        }

        assertThat(videos.findNewestFirst(VideoFilter.all(), 0, VideoRepository.MAX_PAGE_SIZE)).hasSize(VideoRepository.MAX_PAGE_SIZE);
        assertThat(videos.findNewestFirst(VideoFilter.all(), VideoRepository.MAX_PAGE_SIZE, VideoRepository.MAX_PAGE_SIZE)).hasSize(1);
        assertThat(videos.findNewestFirst(VideoFilter.all(), 0, 1)).hasSize(1);
        assertThat(videos.count(VideoFilter.all())).isEqualTo(VideoRepository.MAX_PAGE_SIZE + 1);
    }

    @Test
    void anOffsetBeyondTheLastVideoGivesAnEmptyPage() {
        addVideoCreatedAt(T0);

        assertThat(videos.findNewestFirst(VideoFilter.all(), 1, 10)).isEmpty();
        assertThat(videos.findNewestFirst(VideoFilter.all(), Integer.MAX_VALUE, VideoRepository.MAX_PAGE_SIZE)).isEmpty();
    }

    @Test
    void countsNoVideosInAnEmptyTable() {
        assertThat(videos.count(VideoFilter.all())).isZero();
        assertThat(videos.findNewestFirst(VideoFilter.all(), 0, 10)).isEmpty();
    }

    /**
     * PostgreSQL orders UUIDs by their bytes, unsigned; Java's {@code UUID.compareTo} compares signed
     * numbers and disagrees for ids starting with 8-f. The lowercase text form sorts like PostgreSQL.
     */
    private static String databaseOrder(VideoId id) {
        return id.value().toString();
    }

    private Video addVideoCreatedAt(Instant createdAt) {
        Video video = Video.uploaded(new VideoId(UUID.randomUUID()), new VideoTitle("t"), VideoFormat.MP4, 10,
                createdAt);
        videos.add(video);
        return video;
    }
}
