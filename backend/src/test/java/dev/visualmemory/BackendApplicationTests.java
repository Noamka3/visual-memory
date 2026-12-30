package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.infrastructure.VideoStorageProperties;
import jakarta.servlet.MultipartConfigElement;
import java.net.InetAddress;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class BackendApplicationTests {

    @Autowired
    private VideoStorageProperties videoStorage;

    @Autowired
    private MultipartConfigElement multipartConfig;

    @Autowired
    private ServerProperties server;

    @Test
    void contextLoads() {
    }

    /** Guards src/test/resources/config/application.properties: tests never touch development videos. */
    @Test
    void videoStorageIsAFreshTemporaryDirectoryNotTheDevelopmentOne() {
        Path storageRoot = videoStorage.root().toAbsolutePath().normalize();
        Path temporaryRoot = Path.of(System.getProperty("java.io.tmpdir"), "visual-memory-tests")
                .toAbsolutePath().normalize();

        assertThat(storageRoot.getParent()).isEqualTo(temporaryRoot);
        assertThat(storageRoot.getFileName().toString()).matches("[0-9a-f-]{36}");
    }

    /** The backend has no login, so without a setting only this computer may reach it. */
    @Test
    void listensOnlyOnThisComputerByDefault() {
        assertThat(server.getAddress()).isNotNull().matches(InetAddress::isLoopbackAddress, "is a loopback address");
    }

    /** The application's only multipart configuration is the one derived from the 1GB upload limit. */
    @Test
    void multipartLimitsAreDerivedFromTheUploadLimit() {
        long oneGib = 1024L * 1024 * 1024;
        long multipartOverhead = 1024 * 1024; // boundaries, part headers and the title field

        assertThat(multipartConfig.getMaxFileSize()).isEqualTo(oneGib);
        assertThat(multipartConfig.getMaxRequestSize()).isEqualTo(oneGib + multipartOverhead);
    }

}
