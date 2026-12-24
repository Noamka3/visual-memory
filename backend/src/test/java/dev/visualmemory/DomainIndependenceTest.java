package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Keeps every domain package free of framework code (ARCHITECTURE §3.1): its sources may not
 * refer to Spring, JPA or Hibernate, whether through an import, a static import or a fully
 * qualified name. A domain package is a package named {@code domain} or any package below one.
 * Reads the sources, so it needs no extra dependency.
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
        assertThat(domainSources(MAIN_SOURCES)).as("domain sources found").isNotEmpty();

        assertThat(frameworkReferencesInDomainPackages(MAIN_SOURCES)).isEmpty();
    }

    /** The check itself, on a small source tree: an empty result above proves nothing without it. */
    @Test
    void theCheckCoversDomainPackagesAndThePackagesBelowThemOnly(@TempDir Path sources) throws IOException {
        write(sources.resolve("video/domain/Clean.java"), "// org.springframework is only mentioned", "class Clean {}");
        write(sources.resolve("video/domain/Direct.java"), "import org.springframework.stereotype.Component;");
        write(sources.resolve("video/domain/model/Nested.java"), "class Nested {", "    jakarta.persistence.Id id;", "}");
        write(sources.resolve("video/api/Controller.java"), "import org.springframework.http.HttpStatus;");

        assertThat(frameworkReferencesInDomainPackages(sources))
                .containsExactlyInAnyOrder("video/domain/Direct.java:1", "video/domain/model/Nested.java:2");
    }

    private static List<String> frameworkReferencesInDomainPackages(Path sourceRoot) throws IOException {
        return domainSources(sourceRoot).stream()
                .flatMap(source -> frameworkReferences(sourceRoot, source))
                .toList();
    }

    private static List<Path> domainSources(Path sourceRoot) throws IOException {
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            return files
                    .filter(file -> file.toString().endsWith(".java"))
                    .filter(file -> isInADomainPackage(sourceRoot.relativize(file)))
                    .toList();
        }
    }

    /** True when one of the file's directories is named {@code domain}. */
    private static boolean isInADomainPackage(Path relativeFile) {
        Path directories = relativeFile.getParent();
        if (directories == null) {
            return false;
        }
        for (Path directory : directories) {
            if (directory.toString().equals("domain")) {
                return true;
            }
        }
        return false;
    }

    private static Stream<String> frameworkReferences(Path sourceRoot, Path source) {
        List<String> lines = readLines(source);
        return IntStream.range(0, lines.size())
                .filter(index -> !isCommentLine(lines.get(index)))
                .filter(index -> FORBIDDEN_PACKAGES.stream().anyMatch(lines.get(index)::contains))
                .mapToObj(index -> sourceRoot.relativize(source) + ":" + (index + 1));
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

    private static void write(Path file, String... lines) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, List.of(lines));
    }
}
