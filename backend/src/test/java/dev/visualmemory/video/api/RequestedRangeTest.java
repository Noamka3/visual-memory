package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import dev.visualmemory.video.api.InvalidCatalogRequestException.Reason;
import dev.visualmemory.video.api.RequestedRange.Part;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

/** Reading a Range header and deciding what to send, for a file of 1000 bytes unless stated. */
class RequestedRangeTest {

    private static final long SIZE = 1000;

    @Test
    void withoutARangeHeaderTheWholeFileIsSent() {
        assertThat(RequestedRange.of(new MockHttpServletRequest()).within(SIZE)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "bytes=0-0 | 0 | 0", "bytes=0-499 | 0 | 499", "bytes=500-999 | 500 | 999", "bytes=999-999 | 999 | 999",
            "bytes=0- | 0 | 999", "bytes=999- | 999 | 999", "bytes=400- | 400 | 999",
            "bytes=-1 | 999 | 999", "bytes=-400 | 600 | 999", "bytes=-1000 | 0 | 999", "bytes=-1001 | 0 | 999",
            "bytes=0-999 | 0 | 999", "bytes=0-1000 | 0 | 999", "bytes=998-5000 | 998 | 999",
            "bytes=5-9223372036854775807 | 5 | 999", "bytes=5-9223372036854775808 | 5 | 999",
            "bytes=5-999999999999999999 | 5 | 999", "bytes=5-1000000000000000000 | 5 | 999",
            "bytes=5-123456789012345678901234567890 | 5 | 999", "bytes=-123456789012345678901234567890 | 0 | 999",
            "bytes=-9223372036854775807 | 0 | 999", "bytes=000000000000000000000000000005-000000000000000000000000000007 | 5 | 7",
            "bytes=00-00 | 0 | 0", "bytes=-0001 | 999 | 999",
            "BYTES=1-2 | 1 | 2", "Bytes=1-2 | 1 | 2", "bYTes=1-2 | 1 | 2",
            "'bytes=1-2,' | 1 | 2", "'bytes=,1-2' | 1 | 2", "'bytes=, ,1-2,,' | 1 | 2",
            "'bytes= 1-2' | 1 | 2", "'bytes=1-2 ' | 1 | 2", "'bytes=\t1-2\t' | 1 | 2", "'bytes= \t 1-2 \t ' | 1 | 2"})
    void oneSatisfiableRangeIsServedCutAtTheEndOfTheFile(String header, long start, long end) {
        Optional<Part> part = range(header).within(SIZE);

        assertThat(part).contains(new Part(start, end));
        assertThat(part.orElseThrow().length()).isEqualTo(end - start + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "bytes=1000-", "bytes=1000-1000", "bytes=1000-2000", "bytes=5000-", "bytes=-0", "bytes=-000",
            "bytes=9223372036854775807-", "bytes=9223372036854775808-", "bytes=123456789012345678901234567890-",
            "bytes=123456789012345678901234567890-123456789012345678901234567890",
            "bytes=1000-,2000-", "bytes=-0,1000-", "bytes=-0,-0", "bytes=1000-1001, -0"})
    void rangesThatSelectNoByteAreNotSatisfiableAndTellTheSize(String header) {
        RangeNotSatisfiableException failure =
                catchThrowableOfType(RangeNotSatisfiableException.class, () -> range(header).within(SIZE));

        assertThat(failure).as(header).isNotNull();
        assertThat(failure.sizeBytes()).isEqualTo(SIZE);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "bytes=0-1,5-6", "bytes=0-1,,5-6", "bytes=,0-1, ,5-6,", "bytes=0-1, 5-6", "bytes=0-1 ,5-6", "bytes=0-,-5", "bytes=0-599,400-999", "bytes=0-0,0-0",
            "bytes=0-1,1000-", "bytes=1000-,0-1", "bytes=-0,0-1", "bytes=0-1,-0",
            "bytes=0-0,1-1,2-2,3-3,4-4,5-5,6-6,7-7,8-8,9-9,10-10,11-11,12-12,13-13,14-14,15-15"})
    void severalRangesWithAtLeastOneSatisfiableAreAnsweredWithTheWholeFile(String header) {
        assertThat(range(header).within(SIZE)).as(header).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "items=0-5", "seconds=1-2", "none=0-1", "x=", "x==", "x=bytes=0-1", "pages=abc,,", "byte=0-1", "bytess=0-1",
            "bytes.=0-1", "b!#$%&'*+.^_`|~9-=0-1", "items=" + "0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1,0-1"})
    void anUnknownRangeUnitIsIgnoredWhateverFollowsIt(String header) {
        assertThat(range(header).within(SIZE)).as(header).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", " ", "bytes", "bytes=", "bytes= ", "=", "=0-1", " bytes=0-1", "bytes =0-1", "by tes=0-1", "bytes:0-1",
            "bytes 0-1", "\"bytes\"=0-1", "bytes;=0-1", "bytes,=0-1", "bytés=0-1",
            "bytes=abc", "bytes=-", "bytes=--1", "bytes=1--2", "bytes=1-2-3", "bytes=-1-2", "bytes=1 -2", "bytes=1- 2",
            "bytes=1 - 2", "bytes=+1-2", "bytes=1-+2", "bytes=-+2", "bytes=1.5-2", "bytes=0x1-2", "bytes=1e2-", "bytes=1_0-",
            "bytes=١-٢", "bytes=１-２", "bytes=1-2\n", "bytes=1-2\u00a0", "bytes=\u20031-2", "bytes=1-2;q=1", "bytes=1-2/1000",
            "bytes=2-1", "bytes=1000-999", "bytes=1-0", "bytes=9223372036854775808-5", "bytes=01-00",
            "bytes=9999999999999999999-1000000000000000000", "bytes=123456789012345678901234567891-123456789012345678901234567890",
            "bytes=,", "bytes=,,", "bytes= , ", "bytes=0-1,abc", "bytes=abc,0-1",
            "bytes=0-1,2-1", "bytes=0-1,bytes=2-3", "bytes=0-1;2-3", "bytes=0-1 2-3", "bytes=1000-,abc", "bytes=-0,2-1",
            "bytes=0-0,1-1,2-2,3-3,4-4,5-5,6-6,7-7,8-8,9-9,10-10,11-11,12-12,13-13,14-14,15-15,16-16",
            "bytes=,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,,"})
    void aMalformedByteRangeIsRefusedWithoutAFile(String header) {
        InvalidCatalogRequestException failure =
                catchThrowableOfType(InvalidCatalogRequestException.class, () -> range(header));

        assertThat(failure).as("'%s'", header).isNotNull();
        assertThat(failure.reason()).isEqualTo(Reason.INVALID_RANGE);
    }

    @Test
    void theNumberOfRangesIsLimitedBeforeTheyAreRead() {
        String sixteen = "bytes=0-0" + ",0-0".repeat(RequestedRange.MAX_RANGES - 1);

        assertThat(range(sixteen).within(SIZE)).isEmpty();
        assertThatThrownBy(() -> range(sixteen + ",0-0")).isInstanceOf(InvalidCatalogRequestException.class);
        assertThatThrownBy(() -> range(sixteen + ",")).isInstanceOf(InvalidCatalogRequestException.class);
    }

    @Test
    void theLengthOfTheHeaderIsLimited() {
        String longest = "bytes=" + "0".repeat(RequestedRange.MAX_HEADER_LENGTH - 8) + "7-";

        assertThat(longest).hasSize(RequestedRange.MAX_HEADER_LENGTH);
        assertThat(range(longest).within(SIZE)).contains(new Part(7, 999));
        assertThatThrownBy(() -> range("bytes=0" + longest.substring(6))).isInstanceOf(InvalidCatalogRequestException.class);
        assertThatThrownBy(() -> range("items=" + "x".repeat(RequestedRange.MAX_HEADER_LENGTH)))
                .as("the limit applies to every unit").isInstanceOf(InvalidCatalogRequestException.class);
    }

    @Test
    void aRepeatedRangeHeaderIsMalformedEvenWhenEachIsValid() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Range", "bytes=0-1");
        request.addHeader("Range", "bytes=0-1");

        assertThatThrownBy(() -> RequestedRange.of(request)).isInstanceOf(InvalidCatalogRequestException.class);

        MockHttpServletRequest mixed = new MockHttpServletRequest();
        mixed.addHeader("Range", "items=0-1");
        mixed.addHeader("Range", "bytes=0-1");
        assertThatThrownBy(() -> RequestedRange.of(mixed)).isInstanceOf(InvalidCatalogRequestException.class);
    }

    /** No validator is issued, so the condition can never be confirmed and the range is not served. */
    @ParameterizedTest
    @ValueSource(strings = {"bytes=0-1", "bytes=1000-", "bytes=abc", "bytes=2-1", "items=0-1", ""})
    void withIfRangeTheRangeIsIgnoredWhateverItSays(String header) {
        for (String validator : new String[] {"\"etag\"", "W/\"etag\"", "Wed, 21 Oct 2015 07:28:00 GMT", "", "*"}) {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Range", header);
            request.addHeader("If-Range", validator);

            assertThat(RequestedRange.of(request).within(SIZE)).as("%s with If-Range %s", header, validator).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"11, 10, 10", "15, 10, 14", "20, 10, 19", "21, 10, 19", "9223372036854775807, 10, 19"})
    void theSameRangeIsCutByTheSizeOfEachFile(long size, long start, long end) {
        assertThat(range("bytes=10-19").within(size)).contains(new Part(start, end));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 9, 10})
    void theSameRangeIsNotSatisfiableForAFileThatEndsBeforeIt(long size) {
        assertThatThrownBy(() -> range("bytes=10-19").within(size)).isInstanceOf(RangeNotSatisfiableException.class);
    }

    @Test
    void positionsOfAVeryLargeFileAreExact() {
        long huge = Long.MAX_VALUE;

        assertThat(range("bytes=999999999999999999-").within(huge)).contains(new Part(999_999_999_999_999_999L, huge - 1));
        assertThat(range("bytes=-999999999999999999").within(huge))
                .contains(new Part(huge - 999_999_999_999_999_999L, huge - 1));
        assertThat(range("bytes=0-").within(huge).orElseThrow().length()).isEqualTo(huge);
    }

    private static RequestedRange range(String header) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Range", header);
        return RequestedRange.of(request);
    }
}
