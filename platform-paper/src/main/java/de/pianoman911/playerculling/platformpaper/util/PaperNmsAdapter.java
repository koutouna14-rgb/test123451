package de.pianoman911.playerculling.platformpaper.util;

import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformEntity;
import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformPlayer;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformChunkAccess;
import de.pianoman911.playerculling.platformcommon.util.OcclusionMappings;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;
import de.pianoman911.playerculling.platformpaper.PlayerCullingPlugin;
import de.pianoman911.playerculling.platformpaper.platform.PaperPlatform;
import de.pianoman911.playerculling.platformpaper.platform.PaperWorld;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.Set;

@NullMarked
public interface PaperNmsAdapter {

    static boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    default void init(PlayerCullingPlugin plugin) {
    }

    void injectNetwork(PlayerCullingPlugin plugin);

    void uninjectNetwork(PlayerCullingPlugin plugin);

    void injectWorld(PaperPlatform platform, World world);

    void uninjectWorld(World world);

    @Nullable
    PlatformChunkAccess provideChunkAccess(PaperPlatform platform, World world, int chunkX, int chunkZ);

    int getTrackingDistance(World world);

    void tickChangedBlocks(PaperWorld world);

    int getBlockStateCount();

    void lazyBuildOcclusionMappings(OcclusionMappings occlusionMappings, PaperWorld world);

    void addPairing(PlatformPlayer player, PlatformPlayer... targets);

    /**
     * Shows non-player entities (like villagers) to the player again after they were culled.
     * Adapters which don't support culling of non-player entities can keep this no-op.
     */
    default void addEntityPairing(PlatformPlayer player, PlatformEntity... targets) {
    }

    /**
     * Replaces the given block types by camouflage inside the chunk packets sent to players, see
     * {@code culling.blocks.chunk-packet-camouflage}.
     *
     * @return false if this version does not support it, nothing is changed then
     */
    default boolean enableChunkCamouflage(Set<Material> targets, ChunkCamouflageHandler handler) {
        return false;
    }

    default void disableChunkCamouflage() {
    }

    /**
     * Starts rewriting outgoing chunk, light, block update and effect packets for Anti-FreeCam.
     *
     * @return false if this version does not support it
     */
    default boolean enableFreecam(de.pianoman911.playerculling.platformpaper.freecam.FreecamAccess access) {
        return false;
    }

    default void disableFreecam() {
    }

    /** Sends the chunk again to the player (it passes the freecam rewriting again). */
    default void resendChunk(Player player, int chunkX, int chunkZ) {
    }

    @Nullable
    Vec3d rayTraceBlocks(PaperWorld world, Vec3d start, Vec3d dir, double maxDistance);

    boolean canSeeNametag(Player player, Player target);

    boolean isSpectator(Player player);
}
