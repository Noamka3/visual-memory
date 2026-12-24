package dev.visualmemory.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** The "never logged" checks of every test rely on {@link LogEvents#text()} finding escaped values. */
@ExtendWith(OutputCaptureExtension.class)
class LogEventsTest {

    // As the JSON writer escapes them: the tab, the line break, the quotes and the backslash appear
    // here only as escape sequences, so text() can find their decoded form only by decoding.
    private static final String ECS_LINE = "{\"log\":{\"level\":\"ERROR\",\"logger\":\"dev.Example\"},"
            + "\"message\":\"a \\\"quoted\\\" back\\\\slash\","
            + "\"error\":{\"stack_trace\":\"java.lang.IllegalStateException\\n\\tat dev.Example.run(Example.java:1)\"},"
            + "\"tags\":[\"inside\\tan array\"]}";
    private static final String NOT_JSON = "Picked up JAVA_TOOL_OPTIONS: -Xmx1g";

    @Test
    void textHoldsEveryStringValueDecodedAndOtherLinesHoldWhatIsNotJson(CapturedOutput output) {
        int from = output.length();
        System.out.println(ECS_LINE);
        System.out.println(NOT_JSON);

        LogEvents logs = LogEvents.of(output, from);

        assertThat(logs.text())
                .contains("\tat dev.Example.run(Example.java:1)")
                .contains("a \"quoted\" back\\slash")
                .contains("inside\tan array");
        assertThat(logs.otherLines()).containsExactly(NOT_JSON);
    }
}
