package dev.visualmemory.shared.api;

import jakarta.servlet.http.HttpServletRequest;
import org.apache.coyote.BadRequestException;
import org.apache.tomcat.util.http.fileupload.MultipartStream;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartException;

/**
 * Decides whether a failure to parse a multipart request was the client's fault.
 *
 * <p>A {@link MultipartException} is not proof of a bad request: Tomcat reports a temporary file
 * it cannot write (permissions, full disk) the same way. So a failure counts as the client's only
 * on reliable evidence, never on the text of a message:
 * <ul>
 *   <li>the request's own {@code Content-Type} has no usable multipart boundary;</li>
 *   <li>the cause chain contains {@link MultipartStream.MalformedStreamException} (the body does
 *       not follow the multipart format, for example it ends early) or Tomcat's
 *       {@link BadRequestException} (the request body could not be read as sent: the client
 *       disconnected, or the chunked encoding is invalid; {@code ClientAbortException} is a
 *       subclass).</li>
 * </ul>
 * Anything else is treated as a server failure. The exception types are Tomcat's, which is the
 * embedded server; the causes were observed with real requests (see docs/TESTING.md). Size limits
 * are not handled here: Spring reports them as {@code MaxUploadSizeExceededException}.
 */
public final class MultipartFailures {

    static final int MAX_CAUSE_DEPTH = 8;

    private MultipartFailures() {
    }

    public static boolean isClientFault(MultipartException failure, HttpServletRequest request) {
        return !hasBoundary(request.getContentType()) || hasClientFaultCause(failure);
    }

    private static boolean hasBoundary(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            String boundary = MediaType.parseMediaType(contentType).getParameter("boundary");
            return boundary != null && !unquoted(boundary).isEmpty();
        } catch (InvalidMediaTypeException ex) {
            return false;
        }
    }

    /** Spring keeps the quotes of a parameter value; Tomcat reads {@code boundary=""} as empty. */
    private static String unquoted(String value) {
        boolean quoted = value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"");
        return quoted ? value.substring(1, value.length() - 1) : value;
    }

    private static boolean hasClientFaultCause(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof MultipartStream.MalformedStreamException || current instanceof BadRequestException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
