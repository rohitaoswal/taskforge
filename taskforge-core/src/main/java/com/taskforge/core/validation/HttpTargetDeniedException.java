package com.taskforge.core.validation;

public final class HttpTargetDeniedException extends RuntimeException {

    public HttpTargetDeniedException(String message) {
        super(message);
    }

    public HttpTargetDeniedException(String message, Throwable cause) {
        super(message, cause);
    }
}
