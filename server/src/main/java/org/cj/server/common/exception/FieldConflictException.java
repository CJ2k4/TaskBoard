package org.cj.server.common.exception;

/**
 * An edit started from a value someone else has since changed. Nothing was applied; {@code current}
 * is the resource as it is now, so the client can show what changed and let the user decide.
 */
public class FieldConflictException extends RuntimeException {

    private final transient Object current;

    public FieldConflictException(String message, Object current) {
        super(message);
        this.current = current;
    }

    public Object current() {
        return current;
    }
}
