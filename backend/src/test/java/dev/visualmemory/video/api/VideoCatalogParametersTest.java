package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import dev.visualmemory.video.api.InvalidCatalogRequestException.Reason;
import dev.visualmemory.video.application.VideoPageRequest;
import dev.visualmemory.video.domain.TitleSearch;
import dev.visualmemory.video.domain.VideoFilter;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

class VideoCatalogParametersTest {

    private static final String LIST = "/api/v1/videos";
    private static final String ID = "a4dd640f-70f6-4ee6-a845-1c196c78da5d";

    @Test
    void withoutAQueryStringTheDefaultsApply() {
        assertThat(VideoCatalogParameters.pageRequest(list(null))).isEqualTo(new VideoPageRequest(0, 20));
        assertThat(VideoCatalogParameters.pageRequest(list(""))).isEqualTo(new VideoPageRequest(0, 20));
    }

    @ParameterizedTest
    @CsvSource({
            "page=3, 3, 20", "size=5, 0, 5", "page=2&size=50, 2, 50", "size=50&page=2, 2, 50",
            "page=0&size=1, 0, 1", "size=100, 0, 100", "page=100&size=100, 100, 100", "page=10000&size=1, 10000, 1",
            "page=007&size=010, 7, 10", "page=000000000, 0, 20"})
    void readsPlainNumbers(String query, int page, int size) {
        assertThat(VideoCatalogParameters.pageRequest(list(query))).isEqualTo(new VideoPageRequest(page, size));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // not a plain number
            "page=", "size=", "page", "size", "page=-1", "page=+1", "page=1.0", "page=1e2", "page=0x10", "page=abc",
            "page= 1", "page=1 ", "page=1%20", "page=%31", "page=%00", "page=%zz", "page=1%", "page=1,2", "page=1;2",
            "page=\u0663", "page=\uFF11", "page=1=2", "size=1=2", "page=null", "page=true",
            // too long to be an int, including values that overflow int and long
            "page=1234567890", "page=2147483648", "page=4294967296", "page=9223372036854775808",
            "page=99999999999999999999999999999999", "size=4294967316",
            // out of range
            "size=0", "size=101", "size=999999999", "page=101&size=100", "page=10001&size=1", "page=501",
            "page=999999999&size=100",
            // given twice, even with the same value
            "page=1&page=1", "page=1&page=2", "size=5&size=5", "page=1&size=5&page=1", "page=&page=1"})
    void rejectsPaginationThatIsNotExactlyTheExpectedForm(String query) {
        assertThat(reasonOf(list(query))).isEqualTo(Reason.INVALID_PAGINATION);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "limit=5", "offset=5", "sort=title", "page=1&sort=title", "Page=1", "PAGE=1", "SIZE=5", "pagE=1",
            "%70age=1", "pa%67e=1", "page%3D1", " page=1", "page =1", "page[]=1", "page.x=1",
            "=1", "=", "&", "page=1&", "&page=1", "page=1&&size=5", "a", "page=1&x", "name=MARKER", "Title=a", "titl%65=a"})
    void rejectsAnyOtherParameter(String query) {
        assertThat(reasonOf(list(query))).isEqualTo(Reason.UNEXPECTED_PARAMETER);
    }

    @ParameterizedTest
    @CsvSource({"title=AVL, AVL", "title=AVL+Trees, AVL Trees", "title=%20AVL%20, AVL", "title=100%25, 100%",
            "title=%D7%A2%D7%A5, \u05E2\u05E5", "title=a%26b%3Dc, a&b=c", "title=a=b, a=b"})
    void readsTheTitleToSearchFor(String query, String text) {
        VideoFilter filter = VideoCatalogParameters.pageRequest(list(query)).filter();

        assertThat(filter).isEqualTo(VideoFilter.all().withTitleContaining(new TitleSearch(text)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"title=", "title", "title=+", "title=%", "title=%zz", "title=%FF", "title=%00", "title=a%0Ab",
            "title=%E2%80%8B", "title=a&title=a"})
    void rejectsATitleThatNoVideoCanHave(String query) {
        assertThat(reasonOf(list(query))).isEqualTo(Reason.INVALID_TITLE_SEARCH);
    }

    @Test
    void rejectsPathParametersOnTheList() {
        MockHttpServletRequest request = list(null);
        request.setRequestURI(LIST + ";page=1");

        assertThat(reasonOf(request)).isEqualTo(Reason.UNEXPECTED_PARAMETER);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ID, "A4DD640F-70F6-4EE6-A845-1C196C78DA5D", "A4dd640f-70F6-4ee6-a845-1c196c78DA5d",
            "00000000-0000-0000-0000-000000000000", "ffffffff-ffff-ffff-ffff-ffffffffffff"})
    void acceptsACanonicalUuidInEitherCase(String id) {
        assertThat(VideoCatalogParameters.videoId(details(id), id).value()).isEqualTo(UUID.fromString(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", " ", "abc", "1", "1-1-1-1-1", "a4dd640f-70f6-4ee6-a845-1c196c78da5", "a4dd640f-70f6-4ee6-a845-1c196c78da5d0",
            "a4dd640f70f64ee6a8451c196c78da5d", "{a4dd640f-70f6-4ee6-a845-1c196c78da5d}",
            "urn:uuid:a4dd640f-70f6-4ee6-a845-1c196c78da5d", "a4dd640f-70f6-4ee6-a845-1c196c78da5g",
            "a4dd640f-70f6-4ee6-a845-1c196c78da5d ", " a4dd640f-70f6-4ee6-a845-1c196c78da5d",
            "a4dd640f-70f6-4ee6-a845-1c196c78da5d\n", "a4dd640f_70f6_4ee6_a845_1c196c78da5d",
            "a4dd640f-70f6-4ee6-a8451-c196c78da5d", "-a4dd640f-70f6-4ee6-a845-1c196c78da5",
            "\uFF414dd640f-70f6-4ee6-a845-1c196c78da5d", "content", "null", "../videos"})
    void rejectsAnythingThatIsNotACanonicalUuid(String id) {
        assertThat(reasonOf(() -> VideoCatalogParameters.videoId(details(id), id))).isEqualTo(Reason.INVALID_VIDEO_ID);
    }

    @Test
    void rejectsAMissingId() {
        assertThat(reasonOf(() -> VideoCatalogParameters.videoId(details(ID), null))).isEqualTo(Reason.INVALID_VIDEO_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "page=1", "x=1", "id=" + ID})
    void theDetailsRequestAcceptsNoQueryStringAtAllEvenAnEmptyOne(String query) {
        MockHttpServletRequest request = details(ID);
        request.setQueryString(query);

        assertThat(reasonOf(() -> VideoCatalogParameters.videoId(request, ID))).isEqualTo(Reason.UNEXPECTED_PARAMETER);
    }

    @Test
    void theDetailsRequestAcceptsNoPathParametersAndReportsThemBeforeTheId() {
        MockHttpServletRequest request = details(ID + ";x=1");

        assertThat(reasonOf(() -> VideoCatalogParameters.videoId(request, ID))).isEqualTo(Reason.UNEXPECTED_PARAMETER);
        assertThat(reasonOf(() -> VideoCatalogParameters.videoId(request, "abc"))).isEqualTo(Reason.UNEXPECTED_PARAMETER);
    }

    @Test
    void theExceptionNeverCarriesWhatTheClientSent() {
        InvalidCatalogRequestException failure = catchThrowableOfType(InvalidCatalogRequestException.class,
                () -> VideoCatalogParameters.pageRequest(list("title=%00MARKER-51c2")));

        assertThat(failure.getMessage()).doesNotContain("MARKER").doesNotContain("title");
    }

    private static Reason reasonOf(MockHttpServletRequest request) {
        return reasonOf(() -> VideoCatalogParameters.pageRequest(request));
    }

    private static Reason reasonOf(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        InvalidCatalogRequestException failure = catchThrowableOfType(InvalidCatalogRequestException.class, call);
        assertThat(failure).as("the request must be rejected").isNotNull();
        return failure.reason();
    }

    private static MockHttpServletRequest list(String query) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", LIST);
        request.setQueryString(query);
        return request;
    }

    private static MockHttpServletRequest details(String idInPath) {
        return new MockHttpServletRequest("GET", LIST + "/" + idInPath);
    }
}
