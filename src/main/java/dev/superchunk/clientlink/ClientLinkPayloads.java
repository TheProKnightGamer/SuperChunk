package dev.superchunk.clientlink;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/**
 * The two optional play payloads of the client link. Optional on both ends: a client without the SuperChunk
 * Client mod never sends the first, and a server without SuperChunk never announces the channel, so the
 * client never tries. Wire format (protocol 1), all var-ints. Hello, client to server: protocol, most chunks
 * per tick the client will ask for, flags. Grant, server to client: protocol, chunks per tick granted, most
 * chunks kept in flight, flags. The SuperChunk Client mod registers the same two ids with the same layout
 * when SuperChunk is not installed next to it.
 */
public final class ClientLinkPayloads {
    private ClientLinkPayloads() {
    }

    public record Hello(int protocol, int maxChunksPerTick, int flags) implements CustomPacketPayload {
        public static final Type<Hello> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("superchunk", "clientlink_hello"));
        public static final StreamCodec<FriendlyByteBuf, Hello> CODEC = StreamCodec.of(
            (buf, p) -> buf.writeVarInt(p.protocol).writeVarInt(p.maxChunksPerTick).writeVarInt(p.flags),
            buf -> new Hello(buf.readVarInt(), buf.readVarInt(), buf.readVarInt()));

        @Override
        public Type<Hello> type() {
            return TYPE;
        }
    }

    public record Grant(int protocol, int chunksPerTick, int maxInFlightChunks, int flags) implements CustomPacketPayload {
        public static final Type<Grant> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("superchunk", "clientlink_grant"));
        public static final StreamCodec<FriendlyByteBuf, Grant> CODEC = StreamCodec.of(
            (buf, p) -> buf.writeVarInt(p.protocol).writeVarInt(p.chunksPerTick).writeVarInt(p.maxInFlightChunks).writeVarInt(p.flags),
            buf -> new Grant(buf.readVarInt(), buf.readVarInt(), buf.readVarInt(), buf.readVarInt()));

        @Override
        public Type<Grant> type() {
            return TYPE;
        }
    }

    /** Mod bus. */
    public static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").optional()
            .playToServer(Hello.TYPE, Hello.CODEC, ClientLink::onHello)
            .playToClient(Grant.TYPE, Grant.CODEC, (grant, context) ->
                ClientLinkBridge.onGrant(grant.protocol(), grant.chunksPerTick(), grant.maxInFlightChunks(), grant.flags()));
    }
}
