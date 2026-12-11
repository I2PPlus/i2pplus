package com.maxmind.db;

import java.io.IOException;

/**
 * <p>Signals that the underlying database has been closed.
 */
public class ClosedDatabaseException extends IOException {

    /** <p>Pinned for serialized-form compatibility. */
    private static final long serialVersionUID = 1L;

    /**
     * <p>Create a new ClosedDatabaseException.
     */
    ClosedDatabaseException() {
        super("The MaxMind DB has been closed.");
    }
}
