package dev.visualmemory.folder.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.folder.domain.Folder;
import dev.visualmemory.folder.domain.FolderContents;
import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderName;
import dev.visualmemory.folder.domain.FolderNameTakenException;
import dev.visualmemory.folder.domain.FolderNotFoundException;
import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.folder.domain.FolderTooDeepException;
import dev.visualmemory.folder.domain.ListedFolder;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/** {@link FolderService} and its repository against an isolated PostgreSQL with the real migrations. */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FolderServiceIntegrationTest {

    @Autowired
    private FolderService service;

    @Autowired
    private FolderRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transaction;

    @BeforeEach
    @AfterEach
    void emptyTables() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        jdbc.update("delete from folders");
    }

    @Test
    void listsCoursesAndFoldersByNameWithTheVideosDirectlyInEach() {
        Folder physics = service.createCourse(name("physics"));
        Folder algebra = service.createCourse(name("Algebra"));
        Folder lectures = service.createFolder(name("Lectures"), algebra.id());
        insertVideoIn(algebra);
        insertVideoIn(lectures);
        insertVideoIn(lectures);

        assertThat(service.list()).containsExactly(
                new ListedFolder(algebra, 1), new ListedFolder(lectures, 2), new ListedFolder(physics, 0));
    }

    @Test
    void refusesANameThatIsTakenInTheSamePlaceWhateverItsCase() {
        Folder course = service.createCourse(name("Algebra"));
        service.createFolder(name("Lectures"), course.id());

        assertThatThrownBy(() -> service.createCourse(name(" ALGEBRA "))).isInstanceOf(FolderNameTakenException.class);
        assertThatThrownBy(() -> service.createFolder(name("lectures"), course.id()))
                .isInstanceOf(FolderNameTakenException.class);
        assertThat(service.list()).hasSize(2);
    }

    @Test
    void refusesAFolderInAFolderOrInAMissingCourse() {
        Folder course = service.createCourse(name("Algebra"));
        Folder folder = service.createFolder(name("Lectures"), course.id());

        assertThatThrownBy(() -> service.createFolder(name("Week 1"), folder.id()))
                .isInstanceOf(FolderTooDeepException.class);
        assertThatThrownBy(() -> service.createFolder(name("Week 1"), FolderId.newId()))
                .isInstanceOf(FolderNotFoundException.class);
    }

    @Test
    void renamesOnlyTheGivenFolder() {
        Folder course = service.createCourse(name("Algebra"));
        Folder folder = service.createFolder(name("Lectures"), course.id());

        Folder renamed = service.rename(folder.id(), name("Recordings"));

        assertThat(renamed).isEqualTo(new Folder(folder.id(), name("Recordings"), course.id(), folder.createdAt()));
        assertThat(service.list()).extracting(ListedFolder::folder).containsExactly(course, renamed);
    }

    @Test
    void changesTheCaseOfANameButRefusesTheNameOfAnother() {
        Folder algebra = service.createCourse(name("algebra"));
        service.createCourse(name("Physics"));

        assertThat(service.rename(algebra.id(), name("Algebra")).name()).isEqualTo(name("Algebra"));
        assertThatThrownBy(() -> service.rename(algebra.id(), name("physics")))
                .isInstanceOf(FolderNameTakenException.class);
        assertThatThrownBy(() -> service.rename(FolderId.newId(), name("Other")))
                .isInstanceOf(FolderNotFoundException.class);
    }

    @Test
    void deletesAnEmptyFolderWithoutAConfirmation() {
        Folder course = service.createCourse(name("Algebra"));

        service.deleteIfEmpty(course.id());

        assertThat(service.list()).isEmpty();
        assertThatThrownBy(() -> service.deleteIfEmpty(course.id())).isInstanceOf(FolderNotFoundException.class);
        assertThatThrownBy(() -> service.deleteWithContents(course.id())).isInstanceOf(FolderNotFoundException.class);
    }

    @Test
    void keepsAFolderWithContentsAndCountsWhatIsInItsFoldersToo() {
        Folder course = service.createCourse(name("Algebra"));
        Folder lectures = service.createFolder(name("Lectures"), course.id());
        service.createFolder(name("Exams"), course.id());
        insertVideoIn(course);
        insertVideoIn(lectures);
        insertVideoIn(service.createCourse(name("Physics")));

        assertThatThrownBy(() -> service.deleteIfEmpty(course.id()))
                .isInstanceOfSatisfying(FolderNotEmptyException.class,
                        ex -> assertThat(ex.contents()).isEqualTo(new FolderContents(2, 2)));
        assertThat(service.list()).hasSize(4);
    }

    @Test
    void aCourseWithOnlyEmptyFoldersIsNotEmpty() {
        Folder course = service.createCourse(name("Algebra"));
        service.createFolder(name("Lectures"), course.id());

        assertThatThrownBy(() -> service.deleteIfEmpty(course.id())).isInstanceOf(FolderNotEmptyException.class);
    }

    @Test
    void deletingWithContentsKeepsEveryVideoInNoFolder() {
        Folder course = service.createCourse(name("Algebra"));
        Folder lectures = service.createFolder(name("Lectures"), course.id());
        Folder physics = service.createCourse(name("Physics"));
        insertVideoIn(course);
        insertVideoIn(lectures);
        insertVideoIn(physics);

        service.deleteWithContents(course.id());

        assertThat(service.list()).containsExactly(new ListedFolder(physics, 1));
        assertThat(jdbc.queryForObject("select count(*) from videos where folder_id is null", Integer.class))
                .isEqualTo(2);
    }

    /** Between the check that a folder is empty and its deletion, a video must not get in unnoticed. */
    @Test
    void aVideoCannotEnterAFolderThatIsBeingDeleted() throws Exception {
        Folder course = service.createCourse(name("Algebra"));

        CompletableFuture<Void> lateVideo = transaction.execute(status -> {
            repository.findAndLock(course.id());
            CompletableFuture<Void> insertion = CompletableFuture.runAsync(() -> insertVideoIn(course));
            waitUntilASessionWaitsForALock();
            repository.delete(course.id());
            return insertion;
        });

        assertThatThrownBy(() -> lateVideo.get(10, TimeUnit.SECONDS))
                .hasCauseInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aFolderCannotBeLockedOutsideATransaction() {
        assertThatThrownBy(() -> repository.findAndLock(FolderId.newId()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    /** Fails through the class timeout if no session ever waits. */
    private void waitUntilASessionWaitsForALock() {
        Integer waiting = 0;
        while (waiting == 0) {
            waiting = jdbc.queryForObject("""
                    select count(*) from pg_stat_activity
                    where datname = current_database() and wait_event_type = 'Lock'
                    """, Integer.class);
        }
    }

    private void insertVideoIn(Folder folder) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into videos (id, title, storage_key, content_type, size_bytes, status, created_at, folder_id)
                values (?, 'A video', ?, 'video/mp4', 1, 'UPLOADED', now(), ?)
                """, id, "videos/" + id + ".mp4", folder.id().value());
    }

    private static FolderName name(String text) {
        return new FolderName(text);
    }
}
