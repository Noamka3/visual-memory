package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Keeps every domain package free of framework code (ARCHITECTURE §3.1): its sources may not
 * refer to Spring, JPA or Hibernate, whether through an import, a static import or a fully
 * qualified name. Reads the sources, so it needs no extra dependency.
 *
 * <p>Comment lines are skipped, so documentation may still mention a framework. Runs from the
 * backend directory, as Maven does; elsewhere it fails because it finds no sources.
 */
class DomainIndependenceTest {

    private static final Path MAIN_SOURCES = Path.of("src/main/java/dev/visualmemory");
    private static final List<String> FORBIDDEN_PACKAGES =
            List.of("org.springframework.", "jakarta.persistence.", "org.hibernate.");

    @Test
    void domainPackagesDoNotReferToFrameworks() throws IOException {
        List<Path> domainSources = domainSources();
        assertThat(domainSources).as("domain sources found").isNotEmpty();

        List<String> violations = domainSources.stream()
                .flatMap(DomainIndependenceTest::frameworkReferences)
                .toList();

        assertThat(violations).isEmpty();
    }

    private static List<Path> domainSources() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN_SOURCES)) {
            return files
                    .filter(file -> file.getParent().getFileName().toString().equals("domain"))
                    .filter(file -> file.toString().endsWith(".java"))
                    .toList();
        }
    }

    private static Stream<String> frameworkReferences(Path source) {
        List<String> lines = readLines(source);
        return IntStream.range(0, lines.size())
                .filter(index -> !isCommentLine(lines.get(index)))
                .filter(index -> FORBIDDEN_PACKAGES.stream().anyMatch(lines.get(index)::contains))
                .mapToObj(index -> MAIN_SOURCES.relativize(source) + ":" + (index + 1));
    }

    private static boolean isCommentLine(String line) {
        String stripped = line.strip();
        return stripped.startsWith("//") || stripped.startsWith("/*") || stripped.startsWith("*");
    }

    private static List<String> readLines(Path source) {
        try {
            return Files.readAllLines(source);
        } catch (IOException exception) {
            throw new IllegalStateException("cannot read " + source, exception);
        }
    }
}
