package org.openphc.tiberbu.cce.emitter.exception;

/**
 * Thrown when forwarding a CloudEvent to the CCE Collector fails with a
 * transient condition — a 5xx response, or a network timeout/connection
 * refused. This is the retry trigger for {@code CollectorForwardingService
 * .forward}'s {@code @Retryable}. Once every retry attempt is used up, the
 * caller passes it to {@code CollectorForwardingService.recover}, which throws a
 * new one ("failed after all retries"). The global exception handler maps that
 * to {@code 502 COLLECTOR_FORWARDING_ERROR}.
 */
public class CollectorForwardingException extends RuntimeException {

    public CollectorForwardingException(String message) {
        super(message);
    }

    public CollectorForwardingException(String message, Throwable cause) {
        super(message, cause);
    }
}
