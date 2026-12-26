package dev.asl.ng.runtime;

import android.system.ErrnoException;
import android.system.OsConstants;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileLockInterruptionException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;

/** Structured failures at the NG host API. Guest syscalls still return their original POSIX errno. */
public final class NgFailure extends IOException {
    public enum Operation { PATH, IDENTITY, SNAPSHOT_BACKUP, SNAPSHOT_RESTORE, DEVICE }
    public enum Code {
        INVALID_ARGUMENT, NOT_READY, NOT_FOUND, ACCESS_DENIED, INVALID_SNAPSHOT,
        INTERRUPTED, NO_SPACE, UNAVAILABLE, BUSY, REVOKED, IO_ERROR
    }

    private final Operation operation;
    private final Code code;
    private final Integer errno;

    public NgFailure(Operation operation, Code code, String message) {
        this(operation, code, null, message, null);
    }

    private NgFailure(Operation operation, Code code, Integer errno, String message, Throwable cause) {
        super(message, cause);
        this.operation = operation;
        this.code = code;
        this.errno = errno;
    }

    public Operation operation() { return operation; }
    public Code code() { return code; }
    public Integer errno() { return errno; }

    static NgFailure classify(Operation operation, Throwable failure, Code fallback) {
        if (failure instanceof NgFailure typed) return typed;
        Code code = fallback;
        Integer errno = null;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedIOException || cause instanceof ClosedByInterruptException
                    || cause instanceof FileLockInterruptionException || cause instanceof InterruptedException) {
                code = Code.INTERRUPTED;
                break;
            }
            if (cause instanceof ErrnoException system) {
                errno = system.errno;
                if (errno == OsConstants.EACCES || errno == OsConstants.EPERM) code = Code.ACCESS_DENIED;
                else if (errno == OsConstants.ENOENT) code = Code.NOT_FOUND;
                else if (errno == OsConstants.ENOSPC) code = Code.NO_SPACE;
                else if (errno == OsConstants.EINTR) code = Code.INTERRUPTED;
                break;
            }
            if (cause instanceof AccessDeniedException || cause instanceof SecurityException) code = Code.ACCESS_DENIED;
            else if (cause instanceof NoSuchFileException) code = Code.NOT_FOUND;
            else if (cause instanceof IOException && cause.getMessage() != null
                    && cause.getMessage().contains("No space left on device")) {
                code = Code.NO_SPACE;
                errno = OsConstants.ENOSPC;
            }
        }
        return new NgFailure(operation, code, errno, failure.getMessage(), failure);
    }
}
