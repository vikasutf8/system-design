package com.example.scheduler.common.exception;

public class JobExecutionException extends Exception {

    private final boolean retryable;
    private final String errorClass;

    public JobExecutionException(String message, boolean retryable, String errorClass) {
        super(message);
        this.retryable = retryable;
        this.errorClass = errorClass;
    }

    public JobExecutionException(String message, Throwable cause, boolean retryable, String errorClass) {
        super(message, cause);
        this.retryable = retryable;
        this.errorClass = errorClass;
    }

    public boolean retryable() {
        return retryable;
    }

    public String errorClass() {
        return errorClass;
    }
}
