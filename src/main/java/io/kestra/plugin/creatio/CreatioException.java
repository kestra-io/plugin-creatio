package io.kestra.plugin.creatio;

/**
 * Failure while talking to Creatio. The message is already redacted and actionable.
 */
public class CreatioException extends RuntimeException {
    public CreatioException(String message) {
        super(message);
    }

    public CreatioException(String message, Throwable cause) {
        super(message, cause);
    }
}
