package com.eda.exception;

public class EdaException extends RuntimeException {

    public EdaException(String message) {
        super(message);
    }

    public EdaException(String message, Throwable cause) {
        super(message, cause);
    }
}
