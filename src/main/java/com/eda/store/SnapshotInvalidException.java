package com.eda.store;

import com.eda.exception.EdaException;

/** Thrown when a snapshot bundle fails integrity validation (e.g., recordCount mismatch). */
public class SnapshotInvalidException extends EdaException {

    public SnapshotInvalidException(String message) {
        super(message);
    }

    public SnapshotInvalidException(String message, Throwable cause) {
        super(message, cause);
    }
}
