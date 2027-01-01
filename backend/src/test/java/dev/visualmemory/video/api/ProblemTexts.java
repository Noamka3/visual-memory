package dev.visualmemory.video.api;

/**
 * The fixed {@code detail} text that the video API sends with each problem {@code code}. Clients
 * see these texts and ARCHITECTURE §11.5 promises that they are fixed, so they are written out
 * here and not read from the production code: a text that changes must fail a test.
 *
 * <p>Exception messages and the wording of log lines are not part of that promise and are not
 * listed.
 */
final class ProblemTexts {

    private ProblemTexts() {
    }

    /** The text of a problem from the upload endpoint, which words its database failures itself. */
    static String ofUpload(String code) {
        return switch (code) {
            case "DATABASE_UNAVAILABLE" -> "The service is temporarily unavailable. The upload failed.";
            case "DATABASE_FAILED" -> "The upload failed.";
            default -> sameAtEveryEndpoint(code);
        };
    }

    /** The text of a problem from the catalog endpoints or the content endpoint. */
    static String ofCatalogAndContent(String code) {
        return switch (code) {
            case "DATABASE_UNAVAILABLE" -> "The service is temporarily unavailable.";
            case "DATABASE_FAILED" -> "The request could not be completed.";
            default -> sameAtEveryEndpoint(code);
        };
    }

    private static String sameAtEveryEndpoint(String code) {
        return switch (code) {
            case "MISSING_FIELD", "DUPLICATE_FIELD", "UNEXPECTED_FIELD" ->
                    "The request must contain exactly one 'title' field and one 'file' part, at most one 'folderId'"
                            + " field, and nothing else.";
            case "EMPTY_FILE" -> "The file is empty.";
            case "UNSUPPORTED_CONTENT_TYPE" -> "The file's content type must be video/mp4 or video/webm.";
            case "UNRECOGNIZED_CONTENT" -> "The file is not a recognized MP4 or WebM video.";
            case "CONTENT_TYPE_MISMATCH" -> "The file's declared content type does not match its content.";
            case "UPLOAD_TOO_LARGE" -> "The request exceeds a size or part limit.";
            case "MALFORMED_MULTIPART" -> "The request is not a valid multipart/form-data request.";
            case "UPLOAD_FAILED" -> "The upload could not be received.";
            case "REQUEST_TOO_SLOW" -> "The request arrived too slowly, or stopped.";
            case "TOO_MANY_UPLOADS" -> "The server is receiving as many uploads as it can. Try again in a moment.";
            case "NOT_ENOUGH_DISK_SPACE" -> "The server does not have enough free disk space for this upload.";
            case "LENGTH_REQUIRED" -> "A request with a body must state its size in the Content-Length header.";
            case "TOO_MANY_REQUESTS" -> "The server is busy with other requests. Try again in a moment.";
            case "STORAGE_FAILED" -> "The video could not be stored.";
            case "UPLOAD_OUTCOME_UNKNOWN" -> "The upload could not be confirmed. The video may have been saved under"
                    + " the given videoId; check it before uploading the video again.";
            case "INVALID_PAGINATION" -> "'page' must be 0 or more and 'size' from 1 to 100, each a plain number given"
                    + " at most once, and page x size must not exceed 10000.";
            case "UNEXPECTED_PARAMETER" -> "The request contains a parameter that this endpoint does not accept.";
            case "INVALID_VIDEO_ID" -> "The video id must be a UUID.";
            case "INVALID_TITLE" -> "The title must be 1 to 200 characters long, with at least one visible character.";
            case "INVALID_TITLE_SEARCH" -> "The title to search for must be 1 to 200 characters long, with at least one"
                    + " visible character, and given at most once.";
            case "INVALID_RANGE" -> "The Range header is not a valid byte range.";
            case "VIDEO_NOT_FOUND" -> "No video exists with this id.";
            case "RANGE_NOT_SATISFIABLE" -> "The requested range starts after the end of the video.";
            case "VIDEO_CONTENT_UNAVAILABLE" -> "The video's content cannot be served.";
            case "NOT_FOUND" -> "No resource exists at this address.";
            case "METHOD_NOT_ALLOWED" -> "This method is not supported here.";
            case "NOT_ACCEPTABLE" -> "Not Acceptable.";
            case "UNSUPPORTED_MEDIA_TYPE" -> "This request content type is not supported.";
            case "INTERNAL_ERROR" -> "An unexpected error occurred.";
            default -> throw new AssertionError("No detail text is listed here for the code " + code);
        };
    }
}
