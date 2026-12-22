package dev.visualmemory.video.api;

import static dev.visualmemory.video.api.InvalidUploadRequestException.Reason.DUPLICATE_FIELD;
import static dev.visualmemory.video.api.InvalidUploadRequestException.Reason.MISSING_FIELD;
import static dev.visualmemory.video.api.InvalidUploadRequestException.Reason.UNEXPECTED_FIELD;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;

/**
 * The two parts of an upload request, after checking the parts the server actually received.
 *
 * <p>The check uses the Servlet API's {@link HttpServletRequest#getParts()}, which lists every
 * part, not Spring's parameter or file maps: those merge repeated fields (two titles become
 * {@code "a,b"}), keep only the first of several files, and mix in query parameters. The rules:
 * <ul>
 *   <li>no query string and no path parameters ({@code ;name=value});</li>
 *   <li>exactly one part named {@code title}, sent as a text field (no file name);</li>
 *   <li>exactly one part named {@code file}, sent as a file (with a file name, which is ignored);</li>
 *   <li>no other parts.</li>
 * </ul>
 * Tomcat itself drops parts without a form-data name before they reach the application.
 *
 * @param title the title field, decoded by the container (UTF-8, enforced by Spring Boot)
 */
record UploadRequestParts(String title, Part file) {

    static final String TITLE = "title";
    static final String FILE = "file";

    static UploadRequestParts from(HttpServletRequest request) throws IOException, ServletException {
        if (request.getQueryString() != null || hasPathParameters(request)) {
            throw new InvalidUploadRequestException(UNEXPECTED_FIELD);
        }
        Part title = null;
        Part file = null;
        for (Part part : request.getParts()) {
            boolean isFile = part.getSubmittedFileName() != null;
            if (TITLE.equals(part.getName()) && !isFile) {
                title = onlyOne(title, part);
            } else if (FILE.equals(part.getName()) && isFile) {
                file = onlyOne(file, part);
            } else {
                throw new InvalidUploadRequestException(UNEXPECTED_FIELD);
            }
        }
        if (title == null || file == null) {
            throw new InvalidUploadRequestException(MISSING_FIELD);
        }
        return new UploadRequestParts(request.getParameter(TITLE), file);
    }

    /** {@code /api/v1/videos;name=value}: Spring ignores the part after ';' when matching the route. */
    private static boolean hasPathParameters(HttpServletRequest request) {
        return request.getRequestURI().indexOf(';') >= 0;
    }

    private static Part onlyOne(Part found, Part part) {
        if (found != null) {
            throw new InvalidUploadRequestException(DUPLICATE_FIELD);
        }
        return part;
    }
}
