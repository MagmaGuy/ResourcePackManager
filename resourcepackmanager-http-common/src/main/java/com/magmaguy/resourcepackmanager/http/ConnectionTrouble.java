package com.magmaguy.resourcepackmanager.http;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Says that magmaguy.com cannot be reached for one of its tasks: when that starts, once an hour while it lasts, and
 * when it is over. Every task tries again by itself, some of them for as long as the server runs.
 */
public final class ConnectionTrouble {
    private static final long REMINDER_NANOS = TimeUnit.HOURS.toNanos(1);

    private final String meanwhile;
    private final Consumer<String> warn;
    private final Consumer<String> info;
    private final LongSupplier nanoTime;
    private Long saidNanos;

    /** @param meanwhile a sentence on what does not work for players until then */
    public ConnectionTrouble(String meanwhile, Consumer<String> warn, Consumer<String> info) {
        this(meanwhile, warn, info, System::nanoTime);
    }

    ConnectionTrouble(String meanwhile, Consumer<String> warn, Consumer<String> info, LongSupplier nanoTime) {
        this.meanwhile = meanwhile;
        this.warn = warn;
        this.info = info;
        this.nanoTime = nanoTime;
    }

    /** @return false when this is not an ordinary failure to connect, and the caller has to report it */
    public synchronized boolean failed(Throwable failure) {
        String reason = reason(failure);
        if (reason == null) return false;
        long now = nanoTime.getAsLong();
        if (saidNanos != null && now - saidNanos < REMINDER_NANOS) return true;
        warn.accept("magmaguy.com " + (saidNanos == null ? "" : "still ") + "cannot be reached (" + reason + "). "
                + meanwhile + " ResourcePackManager tries again by itself.");
        saidNanos = now;
        return true;
    }

    /** The task has done what it is for, not only found the host. */
    public synchronized void worked() {
        if (saidNanos == null) return;
        saidNanos = null;
        info.accept("magmaguy.com can be reached again.");
    }

    /** A new start of the task, after a reload for example, says it again. */
    public synchronized void forget() {
        saidNanos = null;
    }

    /** Whether the last try failed for that reason. */
    public synchronized boolean isGoingOn() {
        return saidNanos != null;
    }

    /** Null for everything that is not a host not found, a refused, lost or impossible connection, or a timeout. */
    private static String reason(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException) return "its name was not found";
            if (cause instanceof SocketTimeoutException) return "no answer in time";
            if (cause instanceof SocketException || cause instanceof org.apache.hc.core5.http.NoHttpResponseException)
                return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        }
        return null;
    }
}
