package hms;

final class ApiException extends RuntimeException {
    final int status;
    final int retryAfterSeconds;

    ApiException(int status, String message) {
        this(status, message, 1);
    }

    ApiException(int status, String message, int retryAfterSeconds) {
        super(message);
        this.status = status;
        this.retryAfterSeconds = retryAfterSeconds;
    }
}
