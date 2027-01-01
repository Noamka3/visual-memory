package dev.visualmemory.shared.api;

import org.springframework.core.Ordered;

/**
 * The order of the checks that a request passes before Spring looks at it. No check reads the body, so a
 * refused request costs no more than its headers.
 */
public final class FilterOrder {

    /** First, so that every refusal carries a request identifier. */
    static final int REQUEST_ID = Ordered.HIGHEST_PRECEDENCE;
    static final int ALLOWED_HOST = REQUEST_ID + 1;
    static final int CROSS_SITE_REQUEST = ALLOWED_HOST + 1;
    static final int REQUEST_BODY = CROSS_SITE_REQUEST + 1;
    /** Last, so that a request refused above never takes a place away from an upload. */
    public static final int UPLOAD_CAPACITY = REQUEST_BODY + 1;

    private FilterOrder() {
    }
}
