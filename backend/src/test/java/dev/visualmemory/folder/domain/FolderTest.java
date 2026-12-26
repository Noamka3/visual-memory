package dev.visualmemory.folder.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class FolderTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    void aCourseCanContainAFolder() {
        Folder course = Folder.newCourse(new FolderName("Data Structures"), NOW);

        Folder folder = course.newFolderInside(new FolderName("Lectures"), NOW);

        assertThat(course.isCourse()).isTrue();
        assertThat(folder.isCourse()).isFalse();
        assertThat(folder.parentId()).isEqualTo(course.id());
    }

    @Test
    void aFolderInACourseCannotContainAnother() {
        Folder folder = Folder.newCourse(new FolderName("Course"), NOW).newFolderInside(new FolderName("Lectures"), NOW);

        assertThatThrownBy(() -> folder.newFolderInside(new FolderName("Week 1"), NOW))
                .isInstanceOf(FolderTooDeepException.class);
    }

    @Test
    void aNameIsKeptWithoutTheSpacesAroundIt() {
        assertThat(new FolderName("  מבני נתונים ").value()).isEqualTo("מבני נתונים");
        assertThat(new FolderName(" " + "x".repeat(100) + " ").value()).hasSize(100);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\u200B", "a\nb", "c1\u0085", "a\u0000b", "a\uD800b"})
    void rejectsANameThatIsBlankOrNotPlainText(String name) {
        assertThatThrownBy(() -> new FolderName(name)).isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsANameThatIsTooLong() {
        assertThatThrownBy(() -> new FolderName("x".repeat(101))).isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void neverPrintsTheName() {
        Folder course = Folder.newCourse(new FolderName("private"), NOW);

        assertThat(course.toString()).doesNotContain("private");
    }
}
