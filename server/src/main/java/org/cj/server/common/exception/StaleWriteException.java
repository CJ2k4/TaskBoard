package org.cj.server.common.exception;

/**
 * A write started from a state someone else has since changed: an edited field or a moved card.
 * Nothing was applied; {@code current} is what the client needs to show what changed and let the
 * user decide.
 */
public class StaleWriteException extends RuntimeException {

    private final transient Object current;

    public StaleWriteException(String message, Object current) {
        super(message);
        this.current = current;
    }

    public Object current() {
        return current;
    }
}
