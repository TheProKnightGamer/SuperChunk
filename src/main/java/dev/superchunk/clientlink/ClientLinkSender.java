package dev.superchunk.clientlink;

import net.minecraft.server.level.ServerPlayer;

/** Added to {@code PlayerChunkSender} by {@code MixinPlayerChunkSenderClientLink}. */
public interface ClientLinkSender {
    /**
     * Server thread. The player's client asked for the link. The sender turns it on, and tells the client so,
     * with the next acknowledged batch, and only if every hook of the mixin has been seen running by then.
     */
    void superchunk$requestLink(ServerPlayer player, int maxChunksPerTick, int maxInFlightChunks, int flags);

    boolean superchunk$linked();
}
