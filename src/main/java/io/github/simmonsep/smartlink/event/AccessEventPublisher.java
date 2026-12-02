package io.github.simmonsep.smartlink.event;

/**
 * Non-blocking publish seam used by the redirect path.
 */
public interface AccessEventPublisher {

    /**
     * Enqueues the event. Must never block on the broker and never throw: a redirect that already
     * produced a {@code 302} must not be turned into an error because analytics is degraded.
     */
    void publish(AccessEvent event);

    int queued();
}
