package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.infrastructure.VideoStorageProperties;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class BackendApplicationTests {

	@Autowired
	private VideoStorageProperties videoStorage;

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

}
