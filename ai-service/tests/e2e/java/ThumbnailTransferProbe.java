import dev.visualmemory.BackendApplication;
import dev.visualmemory.aiservice.AiServiceJobClient;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.application.VideoThumbnailRepository;
import dev.visualmemory.video.application.VideoThumbnailService;
import dev.visualmemory.video.domain.VideoId;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.UUID;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Takes over one thumbnail with the backend's own beans, configured as in the jar. The backend does not do
 * this by itself yet (step 2.16), so nothing else would try it as a whole.
 *
 * <p>Run by test_backend_thumbnail_transfer_e2e.py with the classes of the jar. Arguments: the job id, the
 * video id, and where to stop: {@code nowhere}, {@code before-commit} or {@code after-commit}. A stopped
 * program says so and then waits to be killed.
 */
public class ThumbnailTransferProbe {

    public static void main(String[] arguments) {
        JobId jobId = new JobId(UUID.fromString(arguments[0]));
        VideoId videoId = new VideoId(UUID.fromString(arguments[1]));
        StopAfterSaving.stop = arguments[2];
        var application = new SpringApplicationBuilder(BackendApplication.class, StopAfterSaving.class)
                .web(WebApplicationType.NONE)
                // Only the beans that this program asks for: the storage directory belongs to the running backend.
                .lazyInitialization(true);
        try (var context = application.run()) {
            var job = context.getBean(AiServiceJobClient.class).findJob(jobId, videoId);
            boolean isTransferred = context.getBean(VideoThumbnailService.class).transfer(job);
            System.out.println("PROBE transferred " + isTransferred);
        }
    }

    /**
     * Puts a layer around the finished repository, with its rules about transactions: it does the same and
     * then stops, inside the open transaction or after it. As a bean without an order it comes after
     * Spring's own processors.
     */
    static class StopAfterSaving implements BeanPostProcessor {

        private static String stop;

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!(bean instanceof VideoThumbnailRepository repository)) {
                return bean;
            }
            return Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] {VideoThumbnailRepository.class},
                    (proxy, method, arguments) -> {
                        Object result;
                        try {
                            result = method.invoke(repository, arguments);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                        if (method.getName().equals("save")) {
                            stopIfAsked();
                        }
                        return result;
                    });
        }

        private void stopIfAsked() {
            if (stop.equals("before-commit")) {
                waitToBeKilled();
            }
            if (stop.equals("after-commit")) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        waitToBeKilled();
                    }
                });
            }
        }

        private static void waitToBeKilled() {
            System.out.println("PROBE stopped");
            while (true) {
                try {
                    Thread.sleep(Long.MAX_VALUE);
                } catch (InterruptedException ignored) {
                    // Only a kill ends this program.
                }
            }
        }
    }
}
