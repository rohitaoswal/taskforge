package com.taskforge.core.validation;

import java.util.Map;

public class JobValidationException extends RuntimeException {

    private final Map<String, String> fieldErrors;

    public JobValidationException(Map<String, String> fieldErrors) {
        super("Job configuration validation failed");
        this.fieldErrors = Map.copyOf(fieldErrors);
    }

    public Map<String, String> getFieldErrors() {
        return fieldErrors;
    }
}
