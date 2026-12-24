package dev.twme.worldeditsync.paper.clipboard;

/** The remote data arrived completely, but this server cannot use it. Retrying will not help. */
public final class UnreadableClipboardException extends Exception {

    private static final long serialVersionUID = 1L;

    public UnreadableClipboardException(String message, Throwable cause) {
        super(message, cause);
    }
}
