package dev.superchunk.clientlink;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.neoforged.neoforge.network.PacketDistributor;

/** Client-only types; loaded only when {@link ClientLinkBridge#sendHello} is called, which only a client does. */
final class ClientLinkClient {
    private ClientLinkClient() {
    }

    static boolean sendHello(int protocol, int maxChunksPerTick, int flags) {
        ClientPacketListener connection = Minecraft.getInstance().getConnection();
        if (connection == null || !connection.hasChannel(ClientLinkPayloads.Hello.TYPE)) {
            return false;
        }
        PacketDistributor.sendToServer(new ClientLinkPayloads.Hello(protocol, maxChunksPerTick, flags));
        return true;
    }
}
