package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HexFormat;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class JpegSignatureTest {

    @ParameterizedTest(name = "{2}")
    @CsvSource({
        "ffd8ffe000ffd9,   true,  begins and ends like a JPEG",
        "ffd8ffffd9,       true,  nothing between the two ends: only they are looked at",
        "'',               false, empty",
        "ffd8ffd9,         false, too short: both ends would share a byte",
        "ffd8ffe00000,     false, cut off",
        "ffd8ffe000ffd90a, false, something after the end",
        "ffd800e000ffd9,   false, no block after the start",
        "89504e470d0a1a0a, false, PNG",
        "3c68746d6c3e,     false, HTML",
    })
    void looksAtBothEnds(String hex, boolean matches, String description) {
        assertThat(JpegSignature.matches(HexFormat.of().parseHex(hex))).isEqualTo(matches);
    }
}
