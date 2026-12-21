package com.eda.exception;

/** Thrown when another extraction run is already active for the same (dataSourceId, scopeKey, accessMode). */
public class ConcurrentExtractionException extends EdaException {

    public ConcurrentExtractionException(String message) {
        super(message);
    }
}
