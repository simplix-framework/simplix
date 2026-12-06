package dev.simplecore.simplix.stream.core.broadcast;

/**
 * Keeps the senders of the sessions connected to this instance.
 * <p>
 * A transport registers the sender of a session when the session connects and
 * removes it when the session ends. Every {@link BroadcastService} of the module
 * implements it, so a transport works the same with or without a broker.
 */
public interface MessageSenderRegistry {

    /**
     * Register the sender of a session connected to this instance.
     *
     * @param sessionId the session ID
     * @param sender    the sender that writes to the session's connection
     */
    void registerSender(String sessionId, MessageSender sender);

    /**
     * Remove the sender of a session.
     *
     * @param sessionId the session ID
     */
    void unregisterSender(String sessionId);
}
