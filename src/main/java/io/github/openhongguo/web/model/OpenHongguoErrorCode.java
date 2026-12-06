package io.github.openhongguo.web.model;

public enum OpenHongguoErrorCode {
    INVALID_OPTIONS(false, 400),
    PROFILE_NOT_FOUND(false, 404),
    SIGNER_UNAVAILABLE(false, 503),
    AUTHENTICATION_REQUIRED(false, 401),
    NOT_PROTECTED(false, 400),
    DRM_PROTECTED(false, 200),
    ANONYMOUS_LIMITED(false, 429),
    RATE_LIMITED(true, 429),
    TRANSPORT(true, 502),
    SIGNATURE_REJECTED(false, 403),
    CONTENT_UNAVAILABLE(false, 404),
    PARAM_INVALID(false, 400),
    CHALLENGE_REQUIRED(false, 403),
    DEVICE_REJECTED(false, 403),
    END_OF_LIST(false, 200),
    ALBUM_UNAVAILABLE(false, 404);

    private final boolean retryable;
    private final int httpStatus;

    OpenHongguoErrorCode(boolean retryable, int httpStatus) {
        this.retryable = retryable;
        this.httpStatus = httpStatus;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public int getHttpStatus() {
        return httpStatus;
    }
}
