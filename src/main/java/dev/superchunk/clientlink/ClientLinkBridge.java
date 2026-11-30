package dev.superchunk.clientlink;

import java.util.function.Consumer;

/**
 * For the SuperChunk Client mod when it runs in the same game as SuperChunk (singleplayer, or a pack that
 * ships SuperChunk on both sides). A payload id can only be registered once, and here SuperChunk has it, so
 * the client mod reaches the two payloads through this class by name instead of registering its own. Only JDK
 * types in the signatures: the two mods share no classes.
 */
public final class ClientLinkBridge {
    private static volatile Consumer<int[]> grantListener;

    private ClientLinkBridge() {
    }

    /** The client mod wants to hear about grants: {protocol, chunks per tick, max in flight, flags}. */
    public static void setGrantListener(Consumer<int[]> listener) {
        grantListener = listener;
    }

    /** Client side: ask the server for the link if it announced the channel. Returns whether the request went out. */
    public static boolean sendHello(int protocol, int maxChunksPerTick, int flags) {
        return ClientLinkClient.sendHello(protocol, maxChunksPerTick, flags);
    }

    static void onGrant(int protocol, int chunksPerTick, int maxInFlightChunks, int flags) {
        Consumer<int[]> listener = grantListener;
        if (listener != null) {
            listener.accept(new int[] {protocol, chunksPerTick, maxInFlightChunks, flags});
        }
    }
}
