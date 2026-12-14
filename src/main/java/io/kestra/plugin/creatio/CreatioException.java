package io.kestra.plugin.creatio;

public class CreatioException extends RuntimeException {
    private final Integer status;
    private final boolean fatal;

    public CreatioException(String message) {
        this(message, null, false, null);
    }

    public CreatioException(String message, Throwable cause) {
        this(message, null, false, cause);
    }

    CreatioException(String message, Integer status, boolean fatal, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.fatal = fatal;
    }

    // Credentials problems end the task even with errorMode CONTINUE: every later chunk would fail the same way.
    static CreatioException authentication(String message, Integer status) {
        return new CreatioException(message, status, true, null);
    }

    Integer status() {
        return status;
    }

    boolean fatal() {
        return fatal;
    }
}
