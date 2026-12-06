package io.github.openhongguo.web.model;

public class OpenHongguoException extends RuntimeException {
    private final OpenHongguoErrorCode code;
    private final long retryAfterMs;

    public OpenHongguoException(OpenHongguoErrorCode code, String message) {
        this(code, message, 0L, null);
    }

    public OpenHongguoException(OpenHongguoErrorCode code, String message, long retryAfterMs) {
        this(code, message, retryAfterMs, null);
    }

    public OpenHongguoException(OpenHongguoErrorCode code, String message, Throwable cause) {
        this(code, message, 0L, cause);
    }

    public OpenHongguoException(OpenHongguoErrorCode code, String message, long retryAfterMs, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.retryAfterMs = Math.max(0L, retryAfterMs);
    }

    public OpenHongguoErrorCode getCode() {
        return code;
    }

    public boolean isRetryable() {
        return code.isRetryable();
    }

    public long getRetryAfterMs() {
        return retryAfterMs;
    }

    public int getHttpStatus() {
        return code.getHttpStatus();
    }
}
