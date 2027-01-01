package dev.visualmemory.shared.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.unit.DataSize;

class SlowRequestPropertiesTest {

    private static final Duration ALLOWED = Duration.ofSeconds(20);
    private static final DataSize SPEED = DataSize.ofKilobytes(100);

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(SlowRequestConfiguration.class)
            .withPropertyValues("app.slow-requests.max-pause=20s", "app.slow-requests.period=30s",
                    "app.slow-requests.min-bytes-per-second=100KB");

    @Test
    void readsTheSettings() {
        contextRunner.run(context -> assertThat(context.getBean(SlowRequestProperties.class))
                .isEqualTo(new SlowRequestProperties(ALLOWED, Duration.ofSeconds(30), SPEED)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-pause=0s", "max-pause=999ms", "max-pause=11m", "max-pause=-1s", "max-pause=",
            "period=0s", "period=601s", "period=", "min-bytes-per-second=0", "min-bytes-per-second=-1KB",
            "min-bytes-per-second=101MB", "min-bytes-per-second="})
    void anImpossibleSettingStopsTheStartAndIsNamed(String setting) {
        contextRunner.withPropertyValues("app.slow-requests." + setting).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("(app.slow-requests." + setting.split("=")[0] + ") must be between");
        });
    }

    @Test
    void theLimitsOfTheRangesAreAllowed() {
        new SlowRequestProperties(Duration.ofSeconds(1), Duration.ofSeconds(1), DataSize.ofBytes(1));
        new SlowRequestProperties(Duration.ofMinutes(10), Duration.ofMinutes(10), DataSize.ofMegabytes(100));
        assertThatThrownBy(() -> new SlowRequestProperties(null, ALLOWED, SPEED)).isInstanceOf(IllegalStateException.class);
    }
}
