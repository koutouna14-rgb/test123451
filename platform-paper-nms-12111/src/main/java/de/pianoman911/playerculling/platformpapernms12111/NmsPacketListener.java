package de.pianoman911.playerculling.platformpapernms12111;

import com.destroystokyo.paper.util.SneakyThrow;
import de.pianoman911.playerculling.core.culling.CullPlayer;
import de.pianoman911.playerculling.core.culling.CullShip;
import de.pianoman911.playerculling.platformcommon.util.ReflectionUtil;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundSetCameraPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.level.ServerPlayer;

import java.lang.invoke.MethodHandle;

@ChannelHandler.Sharable
public class NmsPacketListener extends ChannelOutboundHandlerAdapter {

    private static final MethodHandle GET_CAMERA_ID = ReflectionUtil.getGetter(ClientboundSetCameraPacket.class, int.class, 0);

    private final CullShip ship;
    private volatile NmsFreecam freecam;

    public void setFreecam(NmsFreecam freecam) {
        this.freecam = freecam;
    }

    public NmsPacketListener(CullShip ship) {
        this.ship = ship;
    }

    @SuppressWarnings("UnstableApiUsage")
    private void handleCamera(ChannelHandlerContext ctx, ClientboundSetCameraPacket packet) {
        ServerPlayer nmsPlayer = ((Connection) ctx.pipeline().get("packet_handler")).getPlayer();
        CullPlayer player = this.ship.getPlayer(nmsPlayer.getUUID());
        if (player == null) {
            return; // cull player is null, ignore
        }
        int cameraId;
        try {
            cameraId = (int) GET_CAMERA_ID.invoke(packet);
        } catch (Throwable throwable) {
            SneakyThrow.sneaky(throwable);
            throw new AssertionError();
        }
        player.setSpectating(cameraId != nmsPlayer.getId());
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg instanceof ClientboundSetCameraPacket packet) {
            this.handleCamera(ctx, packet);
        }
        if (msg instanceof ClientboundSoundPacket sound) {
            Connection soundConnection = (Connection) ctx.pipeline().get("packet_handler");
            ServerPlayer soundPlayer = soundConnection == null ? null : soundConnection.getPlayer();
            if (soundPlayer != null) {
                CullPlayer cullPlayer = this.ship.getPlayer(soundPlayer.getUUID());
                if (cullPlayer != null && cullPlayer.isSoundOfHiddenEntity(sound.getX(), sound.getY(), sound.getZ())) {
                    promise.setSuccess(); // sound of a hidden mob, dropped on purpose
                    return;
                }
            }
        }
        NmsFreecam freecam = this.freecam;
        if (freecam != null && NmsFreecam.isRelevant(msg)) {
            Connection connection = (Connection) ctx.pipeline().get("packet_handler");
            ServerPlayer player = connection == null ? null : connection.getPlayer();
            if (player != null) {
                Object rewritten = freecam.rewrite(player, msg);
                if (rewritten == null) {
                    promise.setSuccess(); // dropped on purpose
                    return;
                }
                msg = rewritten;
            }
        }
        super.write(ctx, msg, promise);
    }
}
