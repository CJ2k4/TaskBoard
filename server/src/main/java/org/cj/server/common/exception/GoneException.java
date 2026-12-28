package org.cj.server.common.exception;

/**
 * Thrown when what the caller asked for existed once but is no longer kept, such as board events
 * older than the replay window. The global exception handler turns it into a 410.
 */
public class GoneException extends RuntimeException {
    public GoneException(String message) {
        super(message);
    }
}
