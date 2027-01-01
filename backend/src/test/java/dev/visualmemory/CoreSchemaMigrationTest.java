package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.support.AiAppJdbc;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Verifies the Flyway migrations for the tables of the schema core against an isolated
 * container: placement and ownership, every constraint, the indexes and cross-schema privileges.
 *
 * <p>Each test inserts rows with fresh random ids, so tests do not depend on one another.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class CoreSchemaMigrationTest {

    private static final String NOT_NULL_VIOLATION = "23502";
    private static final String FOREIGN_KEY_VIOLATION = "23503";
    private static final String UNIQUE_VIOLATION = "23505";
    private static final String CHECK_VIOLATION = "23514";
    private static final String INSUFFICIENT_PRIVILEGE = "42501";
    private static final String VALUE_IS_ALWAYS_GENERATED = "428C9";
    private static final int LARGEST_JPEG_BYTES = 1_000_000;

    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 1, 1, 12, 0, 0, 0, ZoneOffset.UTC);
    private static final List<String> CORE_TABLES = List.of(
            "videos", "ingestion_jobs", "folders", "video_thumbnails", "video_storage", "unattached_files");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AiAppJdbc aiApp;

    @Test
    void migrationsAreAppliedInOrder() {
        List<String> versions = jdbc.queryForList(
                "select version from flyway_schema_history where success order by installed_rank", String.class);
        assertThat(versions).containsExactly("1", "2", "3", "4", "5", "6");
    }

    @Test
    void tablesLiveInCoreAndAreOwnedByBackendApp() {
        for (String table : CORE_TABLES) {
            String owner = jdbc.queryForObject(
                    "select tableowner from pg_tables where schemaname = 'core' and tablename = ?",
                    String.class, table);
            assertThat(owner).as(table).isEqualTo(TestcontainersConfiguration.BACKEND_ROLE);
        }
    }

    @Test
    void acceptsAValidVideoWithAPendingJob() {
        UUID videoId = insertVideo(Map.of());
        // Without submit_attempts, so that the value read back is the column default.
        Map<String, Object> jobRow = new LinkedHashMap<>(jobDefaults(videoId));
        jobRow.remove("submit_attempts");
        insert("ingestion_jobs", jobRow);

        Map<String, Object> job = jdbc.queryForMap(
                "select submit_attempts, last_error, submitted_at from ingestion_jobs where id = ?", jobRow.get("id"));
        assertThat(job.get("submit_attempts")).isEqualTo(0);
        assertThat(job.get("last_error")).isNull();
        assertThat(job.get("submitted_at")).isNull();
        Object duration = jdbc.queryForObject("select duration_ms from videos where id = ?", Object.class, videoId);
        assertThat(duration).isNull();
    }

    @Nested
    class Videos {

        @ParameterizedTest
        @ValueSource(strings = {"id", "title", "storage_key", "content_type", "size_bytes", "status", "created_at"})
        void rejectsMissingRequiredColumn(String column) {
            Map<String, Object> row = new LinkedHashMap<>(videoDefaults());
            row.put(column, null);

            assertViolation(() -> insert("videos", row), NOT_NULL_VIOLATION, null);
        }

        @ParameterizedTest(name = "{0} = {1}")
        @MethodSource("dev.visualmemory.CoreSchemaMigrationTest#invalidVideoValues")
        void rejectsInvalidValue(String column, Object value, String constraint) {
            assertViolation(() -> insertVideo(Map.of(column, value)), CHECK_VIOLATION, constraint);
        }

        @ParameterizedTest
        @ValueSource(strings = {"A", "  Title with spaces around  ", "כותרת בעברית"})
        void acceptsValidTitles(String title) {
            UUID id = insertVideo(Map.of("title", title));
            assertThat(jdbc.queryForObject("select title from videos where id = ?", String.class, id)).isEqualTo(title);
        }

        @Test
        void acceptsTitleOfExactlyTwoHundredCharacters() {
            insertVideo(Map.of("title", "x".repeat(200)));
        }

        @Test
        void acceptsWebmVideos() {
            UUID id = UUID.randomUUID();
            insertVideo(Map.of("id", id, "storage_key", "videos/" + id + ".webm", "content_type", "video/webm"));
        }

        @Test
        void acceptsAPositiveDuration() {
            insertVideo(Map.of("duration_ms", 1L));
        }

        @Test
        void rejectsADuplicateStorageKey() {
            String storageKey = "videos/" + UUID.randomUUID() + ".mp4";
            insertVideo(Map.of("storage_key", storageKey));

            assertViolation(() -> insertVideo(Map.of("storage_key", storageKey)),
                    UNIQUE_VIOLATION, "videos_storage_key_key");
        }
    }

    @Nested
    class IngestionJobs {

        @ParameterizedTest
        @ValueSource(strings = {"id", "video_id", "status", "submit_attempts", "created_at", "updated_at"})
        void rejectsMissingRequiredColumn(String column) {
            Map<String, Object> row = new LinkedHashMap<>(jobDefaults(insertVideo(Map.of())));
            row.put(column, null);

            assertViolation(() -> insert("ingestion_jobs", row), NOT_NULL_VIOLATION, null);
        }

        @Test
        void rejectsAJobForAMissingVideo() {
            assertViolation(() -> insertJob(UUID.randomUUID(), Map.of()),
                    FOREIGN_KEY_VIOLATION, "ingestion_jobs_video_id_fkey");
        }

        @Test
        void preventsDeletingAVideoThatHasJobs() {
            UUID videoId = insertVideo(Map.of());
            insertJob(videoId, Map.of());

            assertViolation(() -> jdbc.update("delete from videos where id = ?", videoId),
                    FOREIGN_KEY_VIOLATION, "ingestion_jobs_video_id_fkey");
        }

        @ParameterizedTest(name = "{0} = {1}")
        @MethodSource("dev.visualmemory.CoreSchemaMigrationTest#invalidJobValues")
        void rejectsInvalidValue(String column, Object value, String constraint) {
            UUID videoId = insertVideo(Map.of());
            assertViolation(() -> insertJob(videoId, Map.of(column, value)), CHECK_VIOLATION, constraint);
        }

        @Test
        void rejectsAPendingJobWithoutADueTime() {
            UUID videoId = insertVideo(Map.of());
            Map<String, Object> row = new LinkedHashMap<>(jobDefaults(videoId));
            row.put("next_attempt_at", null);

            assertViolation(() -> insert("ingestion_jobs", row), CHECK_VIOLATION, "ingestion_jobs_pending_due_check");
        }

        @Test
        void allowsANonPendingJobWithoutADueTime() {
            UUID videoId = insertVideo(Map.of());
            Map<String, Object> row = new LinkedHashMap<>(jobDefaults(videoId));
            row.put("status", "SUBMITTED");
            row.put("next_attempt_at", null);
            row.put("submitted_at", NOW);

            insert("ingestion_jobs", row);
        }

        @Test
        void theDatabaseNumbersTheJobsAndNobodyElse() {
            UUID videoId = insertVideo(Map.of());

            assertViolation(() -> insertJob(videoId, Map.of("accepted_order", 7L)), VALUE_IS_ALWAYS_GENERATED, null);
            UUID jobId = insertJob(videoId, Map.of());
            assertViolation(() -> jdbc.update("update ingestion_jobs set accepted_order = 7 where id = ?", jobId),
                    VALUE_IS_ALWAYS_GENERATED, null);
        }

        /** An identity column alone does not promise different numbers: a sequence can be set back. */
        @Test
        void twoJobsNeverHaveTheSameNumber() {
            UUID jobId = insertJob(insertVideo(Map.of()), Map.of());
            UUID otherVideoId = insertVideo(Map.of());

            assertViolation(() -> jdbc.update("""
                    insert into ingestion_jobs (id, video_id, status, created_at, updated_at, accepted_order)
                    overriding system value
                    select gen_random_uuid(), ?, 'FAILED', created_at, updated_at, accepted_order
                    from ingestion_jobs where id = ?
                    """, otherVideoId, jobId), UNIQUE_VIOLATION, "ingestion_jobs_accepted_order_key");
        }

        @Test
        void acceptsALastErrorOfTheMaximumLength() {
            insertJob(insertVideo(Map.of()), Map.of("last_error", "e".repeat(2000)));
        }
    }

    @Nested
    class VideoThumbnails {

        private UUID videoId;
        private UUID jobId;

        @BeforeEach
        void aVideoWithAJob() {
            videoId = insertVideo(Map.of());
            jobId = insertJob(videoId, Map.of());
        }

        /** Other tests delete all jobs, which is refused while a picture refers to one. */
        @AfterEach
        void removeThePictures() {
            jdbc.update("delete from video_thumbnails");
        }

        @ParameterizedTest
        @ValueSource(strings = {"video_id", "job_id", "jpeg"})
        void rejectsMissingRequiredColumn(String column) {
            Map<String, Object> row = new LinkedHashMap<>(thumbnailDefaults());
            row.put(column, null);

            assertViolation(() -> insert("video_thumbnails", row), NOT_NULL_VIOLATION, null);
        }

        @ParameterizedTest
        @ValueSource(ints = {5, LARGEST_JPEG_BYTES})
        void acceptsTheSmallestAndTheLargestPicture(int size) {
            insertThumbnail(Map.of("jpeg", jpegOfSize(size)));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("dev.visualmemory.CoreSchemaMigrationTest#noJpegs")
        void rejectsWhatDoesNotBeginAndEndLikeAJpegOrIsTooLarge(String name, byte[] content) {
            assertViolation(() -> insertThumbnail(Map.of("jpeg", content)),
                    CHECK_VIOLATION, "video_thumbnails_jpeg_check");
        }

        @Test
        void rejectsASecondPictureOfAVideo() {
            insertThumbnail(Map.of());

            assertViolation(() -> insertThumbnail(Map.of()), UNIQUE_VIOLATION, "video_thumbnails_pkey");
        }

        @Test
        void rejectsAPictureFromAJobOfAnotherVideo() {
            UUID jobOfAnotherVideo = insertJob(insertVideo(Map.of()), Map.of());

            assertViolation(() -> insertThumbnail(Map.of("job_id", jobOfAnotherVideo)),
                    FOREIGN_KEY_VIOLATION, "video_thumbnails_job_fkey");
        }

        @Test
        void rejectsAPictureFromAJobThatDoesNotExist() {
            assertViolation(() -> insertThumbnail(Map.of("job_id", UUID.randomUUID())),
                    FOREIGN_KEY_VIOLATION, "video_thumbnails_job_fkey");
        }

        /** So cleaning up old jobs cannot take away the picture of a video that still exists. */
        @Test
        void preventsDeletingTheJobThatThePictureCameFrom() {
            insertThumbnail(Map.of());
            UUID newerJobId = insertJob(videoId, Map.of());

            assertViolation(() -> jdbc.update("delete from ingestion_jobs where id = ?", jobId),
                    FOREIGN_KEY_VIOLATION, "video_thumbnails_job_fkey");
            assertThat(jdbc.update("delete from ingestion_jobs where id = ?", newerJobId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from video_thumbnails where video_id = ?",
                    Integer.class, videoId)).isEqualTo(1);
        }

        private void insertThumbnail(Map<String, Object> overrides) {
            Map<String, Object> row = new LinkedHashMap<>(thumbnailDefaults());
            row.putAll(overrides);
            insert("video_thumbnails", row);
        }

        private Map<String, Object> thumbnailDefaults() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("video_id", videoId);
            row.put("job_id", jobId);
            row.put("jpeg", jpegOfSize(100));
            return row;
        }
    }

    @Nested
    class Folders {

        @ParameterizedTest
        @ValueSource(strings = {"id", "name", "created_at"})
        void rejectsMissingRequiredColumn(String column) {
            Map<String, Object> row = new LinkedHashMap<>(folderDefaults());
            row.put(column, null);

            assertViolation(() -> insert("folders", row), NOT_NULL_VIOLATION, null);
        }

        @ParameterizedTest(name = "{0} = {1}")
        @MethodSource("dev.visualmemory.CoreSchemaMigrationTest#invalidFolderValues")
        void rejectsInvalidValue(String column, Object value, String constraint) {
            assertViolation(() -> insertFolder(Map.of(column, value)), CHECK_VIOLATION, constraint);
        }

        @Test
        void rejectsAFolderInAMissingCourse() {
            assertViolation(() -> insertFolder(Map.of("parent_id", UUID.randomUUID())),
                    FOREIGN_KEY_VIOLATION, "folders_parent_id_fkey");
        }

        @Test
        void rejectsTheSameCourseNameInAnotherCase() {
            String name = "Course " + UUID.randomUUID();
            insertFolder(Map.of("name", name));

            assertViolation(() -> insertFolder(Map.of("name", name.toUpperCase())),
                    UNIQUE_VIOLATION, "folders_parent_id_name_key");
        }

        @Test
        void allowsTheSameNameInTwoCourses() {
            insertFolder(Map.of("name", "Lectures", "parent_id", insertFolder(Map.of())));
            insertFolder(Map.of("name", "Lectures", "parent_id", insertFolder(Map.of())));
        }

        @Test
        void rejectsAVideoInAMissingFolder() {
            assertViolation(() -> insertVideo(Map.of("folder_id", UUID.randomUUID())),
                    FOREIGN_KEY_VIOLATION, "videos_folder_id_fkey");
        }

        @Test
        void deletingACourseDeletesItsFoldersAndKeepsTheirVideosInNoFolder() {
            UUID course = insertFolder(Map.of());
            UUID folder = insertFolder(Map.of("parent_id", course));
            UUID video = insertVideo(Map.of("folder_id", folder));

            jdbc.update("delete from folders where id = ?", course);

            assertThat(jdbc.queryForObject("select count(*) from folders where id = ?", Integer.class, folder)).isZero();
            assertThat(jdbc.queryForMap("select folder_id from videos where id = ?", video)).containsEntry("folder_id", null);
        }
    }

    @Nested
    class UnattachedFiles {

        @ParameterizedTest
        @ValueSource(strings = {"storage_key", "storage_id", "state", "created_at"})
        void rejectsMissingRequiredColumn(String column) {
            Map<String, Object> row = new LinkedHashMap<>(noteDefaults());
            row.put(column, null);

            assertViolation(() -> insert("unattached_files", row), NOT_NULL_VIOLATION, null);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"../etc/passwd", "videos/not-a-uuid.mp4", ".incoming/0f8fad5b-d9cb-469f-a165-70867728950e.mp4",
                "videos/0f8fad5b-d9cb-469f-a165-70867728950e.mp4/x", "videos/0F8FAD5B-D9CB-469F-A165-70867728950E.mp4"})
        void rejectsAKeyThatIsNotAVideoFile(String key) {
            assertViolation(() -> insertNote(Map.of("storage_key", key)),
                    CHECK_VIOLATION, "unattached_files_storage_key_check");
        }

        @Test
        void rejectsAnUnknownState() {
            assertViolation(() -> insertNote(Map.of("state", "DELETED")), CHECK_VIOLATION, "unattached_files_state_check");
        }

        @Test
        void rejectsASecondNoteAboutTheSameFile() {
            String key = "videos/" + UUID.randomUUID() + ".mp4";
            insertNote(Map.of("storage_key", key));

            assertViolation(() -> insertNote(Map.of("storage_key", key, "state", "TO_DELETE")),
                    UNIQUE_VIOLATION, "unattached_files_pkey");
        }

        @Test
        void rejectsANoteAboutAnotherStorage() {
            assertViolation(() -> insertNote(Map.of("storage_id", UUID.randomUUID())),
                    FOREIGN_KEY_VIOLATION, "unattached_files_storage_id_fkey");
        }

        @Test
        void aDatabaseHasOnlyOneStorage() {
            assertViolation(() -> insert("video_storage", Map.of("id", UUID.randomUUID())),
                    UNIQUE_VIOLATION, "video_storage_is_only_row_key");
            assertViolation(() -> insert("video_storage", Map.of("id", UUID.randomUUID(), "is_only_row", false)),
                    CHECK_VIOLATION, "video_storage_is_only_row_check");
        }

        private void insertNote(Map<String, Object> overrides) {
            Map<String, Object> row = new LinkedHashMap<>(noteDefaults());
            row.putAll(overrides);
            insert("unattached_files", row);
        }

        /** The row in video_storage is from the start of the application. */
        private Map<String, Object> noteDefaults() {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("storage_key", "videos/" + UUID.randomUUID() + ".mp4");
            row.put("storage_id", jdbc.queryForObject("select id from video_storage", UUID.class));
            row.put("state", "UPLOADING");
            row.put("created_at", NOW);
            return row;
        }
    }

    @Nested
    class Indexes {

        @Test
        void videosOfAFolderAreIndexed() {
            assertThat(indexDefinition("videos_folder_id_idx")).endsWith("USING btree (folder_id)");
        }

        @Test
        void dispatcherScanIndexCoversStatusThenDueTime() {
            assertThat(indexDefinition("ingestion_jobs_status_next_attempt_idx"))
                    .endsWith("USING btree (status, next_attempt_at)");
        }

        @Test
        void videoJobsIndexCoversVideoThenNewestFirst() {
            assertThat(indexDefinition("ingestion_jobs_video_id_accepted_order_idx"))
                    .endsWith("USING btree (video_id, accepted_order DESC)");
        }

        @Test
        void storageKeyIsBackedByAUniqueIndex() {
            assertThat(indexDefinition("videos_storage_key_key"))
                    .startsWith("CREATE UNIQUE INDEX")
                    .endsWith("USING btree (storage_key)");
        }

        private String indexDefinition(String name) {
            return jdbc.queryForObject(
                    "select indexdef from pg_indexes where schemaname = 'core' and indexname = ?", String.class, name);
        }
    }

    @Nested
    class Privileges {

        @Test
        void publicHasNoPrivilegesOnCoreTables() {
            Integer publicGrants = jdbc.queryForObject("""
                    select count(*)
                    from pg_class c
                    join pg_namespace n on n.oid = c.relnamespace
                    cross join lateral aclexplode(coalesce(c.relacl, acldefault('r', c.relowner))) acl
                    where n.nspname = 'core' and acl.grantee = 0
                      and c.relname = any (?)
                    """, Integer.class, (Object) CORE_TABLES.toArray(String[]::new));
            assertThat(publicGrants).isZero();
        }

        @Test
        void aiAppHasNoPrivilegesOnCore() {
            // Asked through backend_app: ai_app cannot even resolve names in a schema it may not use.
            assertThat(roleHas("has_schema_privilege(?, 'core', 'USAGE')")).isFalse();
            for (String table : CORE_TABLES) {
                assertThat(roleHas("has_table_privilege(?, 'core.%s', 'SELECT, INSERT, UPDATE, DELETE')"
                        .formatted(table))).as(table).isFalse();
            }
        }

        @Test
        void aiAppCannotReadOrWriteCoreTables() {
            for (String table : CORE_TABLES) {
                assertViolation(() -> aiApp.jdbc().queryForObject("select count(*) from core." + table, Integer.class),
                        INSUFFICIENT_PRIVILEGE, null);
            }
            assertViolation(() -> aiApp.jdbc().update("delete from core.videos"), INSUFFICIENT_PRIVILEGE, null);
        }

        @Test
        void aiAppConnectsAsItself() {
            assertThat(aiApp.jdbc().queryForObject("select current_user", String.class)).isEqualTo(AiAppJdbc.AI_ROLE);
        }

        /** The function call is a fixed literal from this test; the role is a bound parameter. */
        private boolean roleHas(String privilegeFunctionCall) {
            return Boolean.TRUE.equals(
                    jdbc.queryForObject("select " + privilegeFunctionCall, Boolean.class, AiAppJdbc.AI_ROLE));
        }
    }

    static Stream<Arguments> invalidVideoValues() {
        return Stream.of(
                Arguments.of("title", "", "videos_title_check"),
                Arguments.of("title", "   ", "videos_title_check"),
                Arguments.of("title", "x".repeat(201), "videos_title_check"),
                Arguments.of("title", "line\nbreak", "videos_title_check"),
                Arguments.of("title", "tab\there", "videos_title_check"),
                // A C1 control character: [[:cntrl:]] matches it in the en_US.utf8 locale; VideoTitle relies on it.
                Arguments.of("title", "c1\u0085", "videos_title_check"),
                Arguments.of("storage_key", "../etc/passwd", "videos_storage_key_check"),
                Arguments.of("storage_key", "videos/not-a-uuid.mp4", "videos_storage_key_check"),
                Arguments.of("storage_key", "videos/" + UUID.randomUUID() + ".avi", "videos_storage_key_check"),
                Arguments.of("storage_key", "videos/" + UUID.randomUUID().toString().toUpperCase() + ".mp4",
                        "videos_storage_key_check"),
                Arguments.of("storage_key", "other/" + UUID.randomUUID() + ".mp4", "videos_storage_key_check"),
                // A valid key with something before or after it: the whole value must be the key.
                Arguments.of("storage_key", "x/videos/" + UUID.randomUUID() + ".mp4", "videos_storage_key_check"),
                Arguments.of("storage_key", "videos/" + UUID.randomUUID() + ".mp4/x", "videos_storage_key_check"),
                Arguments.of("content_type", "video/quicktime", "videos_content_type_check"),
                Arguments.of("content_type", "VIDEO/MP4", "videos_content_type_check"),
                Arguments.of("size_bytes", 0L, "videos_size_bytes_check"),
                Arguments.of("size_bytes", -1L, "videos_size_bytes_check"),
                Arguments.of("duration_ms", 0L, "videos_duration_ms_check"),
                Arguments.of("duration_ms", -5L, "videos_duration_ms_check"),
                Arguments.of("status", "DELETED", "videos_status_check"),
                Arguments.of("status", "uploaded", "videos_status_check"));
    }

    static Stream<Arguments> invalidJobValues() {
        return Stream.of(
                Arguments.of("status", "CANCELLED", "ingestion_jobs_status_check"),
                Arguments.of("status", "pending", "ingestion_jobs_status_check"),
                Arguments.of("submit_attempts", -1, "ingestion_jobs_submit_attempts_check"),
                Arguments.of("last_error", "e".repeat(2001), "ingestion_jobs_last_error_check"),
                Arguments.of("updated_at", NOW.minusSeconds(1), "ingestion_jobs_updated_at_check"));
    }

    static Stream<Arguments> noJpegs() {
        byte[] withoutEnd = jpegOfSize(100);
        withoutEnd[99] = 0;
        byte[] withoutStart = jpegOfSize(100);
        withoutStart[2] = 0;
        return Stream.of(
                Arguments.of("empty", new byte[0]),
                Arguments.of("start and end share a byte",
                        new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9}),
                Arguments.of("cut off", withoutEnd),
                Arguments.of("another kind of file", withoutStart),
                Arguments.of("one byte too large", jpegOfSize(LARGEST_JPEG_BYTES + 1)));
    }

    /** Begins and ends like a JPEG; everything between is zero. */
    private static byte[] jpegOfSize(int size) {
        byte[] content = new byte[size];
        content[0] = (byte) 0xFF;
        content[1] = (byte) 0xD8;
        content[2] = (byte) 0xFF;
        content[size - 2] = (byte) 0xFF;
        content[size - 1] = (byte) 0xD9;
        return content;
    }

    static Stream<Arguments> invalidFolderValues() {
        return Stream.of(
                Arguments.of("name", "", "folders_name_check"),
                Arguments.of("name", "   ", "folders_name_check"),
                Arguments.of("name", " padded ", "folders_name_check"),
                Arguments.of("name", "x".repeat(101), "folders_name_check"),
                Arguments.of("name", "line\nbreak", "folders_name_check"),
                Arguments.of("name", "c1\u0085", "folders_name_check"));
    }

    private UUID insertFolder(Map<String, Object> overrides) {
        Map<String, Object> row = new LinkedHashMap<>(folderDefaults());
        row.putAll(overrides);
        insert("folders", row);
        return (UUID) row.get("id");
    }

    /** The name is random: course names are unique, and tests do not depend on one another. */
    private static Map<String, Object> folderDefaults() {
        UUID id = UUID.randomUUID();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", "Folder " + id);
        row.put("created_at", NOW);
        return row;
    }

    private UUID insertVideo(Map<String, Object> overrides) {
        Map<String, Object> row = new LinkedHashMap<>(videoDefaults());
        row.putAll(overrides);
        insert("videos", row);
        return (UUID) row.get("id");
    }

    private UUID insertJob(UUID videoId, Map<String, Object> overrides) {
        Map<String, Object> row = new LinkedHashMap<>(jobDefaults(videoId));
        row.putAll(overrides);
        insert("ingestion_jobs", row);
        return (UUID) row.get("id");
    }

    private static Map<String, Object> videoDefaults() {
        UUID id = UUID.randomUUID();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("title", "A test video");
        row.put("storage_key", "videos/" + id + ".mp4");
        row.put("content_type", "video/mp4");
        row.put("size_bytes", 1024L);
        row.put("status", "UPLOADED");
        row.put("created_at", NOW);
        return row;
    }

    private static Map<String, Object> jobDefaults(UUID videoId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.randomUUID());
        row.put("video_id", videoId);
        row.put("status", "PENDING");
        row.put("submit_attempts", 0);
        row.put("next_attempt_at", NOW);
        row.put("created_at", NOW);
        row.put("updated_at", NOW);
        return row;
    }

    /** Table and column names come only from this test's fixed maps; values are bound parameters. */
    private void insert(String table, Map<String, Object> row) {
        String columns = String.join(", ", row.keySet());
        String placeholders = String.join(", ", row.keySet().stream().map(column -> "?").toList());
        jdbc.update("insert into " + table + " (" + columns + ") values (" + placeholders + ")",
                row.values().toArray());
    }

    /**
     * Asserts that PostgreSQL rejected the statement with the given SQLSTATE and, when given,
     * the given constraint name, so each case proves the intended constraint fired.
     */
    private static void assertViolation(Runnable statement, String sqlState, String constraint) {
        assertThatThrownBy(statement::run)
                .isInstanceOfSatisfying(DataAccessException.class, exception -> {
                    SQLException cause = (SQLException) exception.getMostSpecificCause();
                    assertThat(cause.getSQLState()).isEqualTo(sqlState);
                    if (constraint != null) {
                        ServerErrorMessage serverError = ((PSQLException) cause).getServerErrorMessage();
                        assertThat(serverError).isNotNull();
                        assertThat(serverError.getConstraint()).isEqualTo(constraint);
                    }
                });
    }
}
