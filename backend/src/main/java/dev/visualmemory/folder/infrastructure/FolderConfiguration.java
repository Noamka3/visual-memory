package dev.visualmemory.folder.infrastructure;

import dev.visualmemory.folder.application.FolderService;
import dev.visualmemory.folder.domain.FolderRepository;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/** Wires {@link FolderService}, which is plain Java like the other application services. */
@Configuration(proxyBeanMethods = false)
public class FolderConfiguration {

    @Bean
    FolderService folderService(FolderRepository folders, PlatformTransactionManager transactionManager, Clock clock) {
        return new FolderService(folders, transactionManager, clock);
    }
}
