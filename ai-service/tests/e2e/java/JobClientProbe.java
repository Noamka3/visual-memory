import dev.visualmemory.aiservice.AiServiceException;
import dev.visualmemory.aiservice.AiServiceJobClient;
import dev.visualmemory.aiservice.infrastructure.AiServiceClientConfiguration;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;

/**
 * Asks the running ai-service about jobs with the backend's own client, configured as in the jar.
 * Nothing in the backend starts a question yet (step 2.16), so nothing else would try the two together.
 *
 * <p>Run by test_backend_job_client_e2e.py with the classes of the jar. Every argument is
 * {@code <job id>:<video id>}. For each it prints one line: the state, and then the thumbnail.
 */
public class JobClientProbe {

    public static void main(String[] pairs) {
        var application = new SpringApplicationBuilder(AiServiceClientConfiguration.class, RestClientAutoConfiguration.class)
                .web(WebApplicationType.NONE);
        try (var context = application.run()) {
            AiServiceJobClient client = context.getBean(AiServiceJobClient.class);
            for (String pair : pairs) {
                String[] ids = pair.split(":");
                JobId jobId = new JobId(UUID.fromString(ids[0]));
                VideoId videoId = new VideoId(UUID.fromString(ids[1]));
                String state = resultOf(() -> stateOf(client, jobId, videoId));
                String thumbnail = resultOf(() -> thumbnailOf(client, jobId));
                System.out.println("PROBE " + state + " | " + thumbnail);
            }
        }
    }

    private static String stateOf(AiServiceJobClient client, JobId jobId, VideoId videoId) {
        var job = client.findJob(jobId, videoId);
        return job.status() + " " + job.currentStep() + " " + job.durationMs() + " " + job.hasThumbnail();
    }

    private static String thumbnailOf(AiServiceJobClient client, JobId jobId) {
        return client.fetchThumbnail(jobId).map(jpeg -> jpeg.length + " " + sha256(jpeg)).orElse("none");
    }

    private static String resultOf(Supplier<String> question) {
        try {
            return question.get();
        } catch (AiServiceException failure) {
            return failure.getClass().getSimpleName();
        }
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
