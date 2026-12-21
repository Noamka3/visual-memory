package dev.visualmemory.ingestion.domain;

import static dev.visualmemory.ingestion.domain.JobStatus.FAILED;
import static dev.visualmemory.ingestion.domain.JobStatus.PENDING;
import static dev.visualmemory.ingestion.domain.JobStatus.PROCESSING;
import static dev.visualmemory.ingestion.domain.JobStatus.SUBMITTED;
import static dev.visualmemory.ingestion.domain.JobStatus.SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Checks every pair of statuses against the state diagram of ARCHITECTURE §5.2. */
class JobStatusTest {

    private static final Map<JobStatus, Set<JobStatus>> ALLOWED = Map.of(
            PENDING, EnumSet.of(PENDING, SUBMITTED, FAILED),
            SUBMITTED, EnumSet.of(PROCESSING, PENDING),
            PROCESSING, EnumSet.of(SUCCEEDED, FAILED, PENDING),
            SUCCEEDED, EnumSet.noneOf(JobStatus.class),
            FAILED, EnumSet.noneOf(JobStatus.class));

    @Test
    void allowsExactlyTheTransitionsOfTheStateDiagram() {
        for (JobStatus from : JobStatus.values()) {
            for (JobStatus to : JobStatus.values()) {
                assertThat(from.canTransitionTo(to))
                        .as("%s -> %s", from, to)
                        .isEqualTo(ALLOWED.get(from).contains(to));
            }
        }
    }

    @Test
    void valuesMatchTheDatabaseCheckConstraint() {
        assertThat(JobStatus.values()).extracting(Enum::name)
                .containsExactly("PENDING", "SUBMITTED", "PROCESSING", "SUCCEEDED", "FAILED");
    }
}
