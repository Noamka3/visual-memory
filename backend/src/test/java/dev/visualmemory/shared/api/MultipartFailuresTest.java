package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import org.apache.catalina.connector.ClientAbortException;
import org.apache.coyote.BadRequestException;
import org.apache.tomcat.util.http.fileupload.FileUploadException;
import org.apache.tomcat.util.http.fileupload.MultipartStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.multipart.MultipartException;

/**
 * The cause chains are the ones embedded Tomcat produced in a probe for each case (see
 * docs/TESTING.md, "Upload API tests"); messages are never inspected.
 */
class MultipartFailuresTest {

    private static final String WITH_BOUNDARY = "multipart/form-data; boundary=abc";

    @Test
    void aMultipartContentTypeWithoutABoundaryIsAClientFault() {
        MultipartException failure = new MultipartException("x", new FileUploadException("x"));

        assertThat(MultipartFailures.isClientFault(failure, request("multipart/form-data"))).isTrue();
        assertThat(MultipartFailures.isClientFault(failure, request("multipart/form-data; boundary="))).isTrue();
        assertThat(MultipartFailures.isClientFault(failure, request("multipart/form-data; boundary=\"\""))).isTrue();
        assertThat(MultipartFailures.isClientFault(failure, request("not a media type"))).isTrue();
        assertThat(MultipartFailures.isClientFault(failure, request(null))).isTrue();
    }

    @Test
    void aBodyThatEndsTooEarlyIsAClientFault() {
        MultipartException failure = new MultipartException("x",
                new FileUploadException("x", new MultipartStream.MalformedStreamException("x")));

        assertThat(MultipartFailures.isClientFault(failure, request(WITH_BOUNDARY))).isTrue();
    }

    @Test
    void aClientThatDisconnectedOrSentAnInvalidChunkedBodyIsAClientFault() {
        MultipartException failure = new MultipartException("x",
                new FileUploadException("x", new ClientAbortException(new EOFException())));
        MultipartException invalidChunk = new MultipartException("x",
                new FileUploadException("x", new BadRequestException("x")));

        assertThat(MultipartFailures.isClientFault(failure, request(WITH_BOUNDARY))).isTrue();
        assertThat(MultipartFailures.isClientFault(invalidChunk, request(WITH_BOUNDARY))).isTrue();
    }

    @Test
    void anUnwritableTemporaryDirectoryIsNotAClientFault() {
        MultipartException failure = new MultipartException("x",
                new FileUploadException("x", new FileNotFoundException("Permission denied")));

        assertThat(MultipartFailures.isClientFault(failure, request(WITH_BOUNDARY))).isFalse();
    }

    @Test
    void anUnidentifiedFailureIsNotAClientFault() {
        assertThat(MultipartFailures.isClientFault(new MultipartException("x"), request(WITH_BOUNDARY))).isFalse();
        assertThat(MultipartFailures.isClientFault(new MultipartException("x", new IOException("disk full")),
                request(WITH_BOUNDARY))).isFalse();
    }

    @Test
    void theCauseChainIsSearchedOnlyToABoundedDepth() {
        Throwable cause = new MultipartStream.MalformedStreamException("x");
        for (int i = 0; i < MultipartFailures.MAX_CAUSE_DEPTH; i++) {
            cause = new IOException("wrapper", cause);
        }

        assertThat(MultipartFailures.isClientFault(new MultipartException("x", cause), request(WITH_BOUNDARY))).isFalse();
    }

    private static MockHttpServletRequest request(String contentType) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/videos");
        request.setContentType(contentType);
        return request;
    }
}
