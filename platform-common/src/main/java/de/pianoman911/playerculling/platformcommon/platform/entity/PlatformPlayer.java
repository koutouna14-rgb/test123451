package de.pianoman911.playerculling.platformcommon.platform.entity;

import de.pianoman911.playerculling.platformcommon.platform.world.PlatformWorld;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;
import net.kyori.adventure.bossbar.BossBar;
import org.jspecify.annotations.NullMarked;

@NullMarked
public interface PlatformPlayer extends PlatformLivingEntity {

    /**
     * Can block culling for this player. For example, if the player is dead
     */
    boolean shouldPreventCulling();

    boolean isSpectator();

    int getTrackingDistance();

    Vec3d getDirection();

    Vec3d getEyePosition();

    double getYaw();

    double getPitch();

    /**
     * @return the blindness ticks, or -1 if the player is not blind
     */
    long getBlindnessTicks();

    boolean isGlowing();

    /**
     * @return the darkness ticks, or -1 if the player is not dark
     */
    long getDarknessTicks();

    boolean canSeeNameTag(PlatformPlayer targetPlayer);

    boolean isSneaking();

    boolean isOnline();

    void showBossBar(BossBar bossBar);

    void hideBossBar(BossBar bossBar);

    void addDirectPairing(PlatformPlayer... players);

    /**
     * Immediately shows non-player entities to this player, if they are in the tracking range.
     * Platforms which don't support culling of non-player entities can keep this no-op.
     */
    default void addDirectEntityPairing(PlatformEntity... entities) {
    }

    /**
     * Hides/reveals culled blocks (chests, crafting tables, ...) for this player.
     * Platforms which don't support block culling can keep this no-op.
     *
     * @param world  the world the positions belong to
     * @param hide   packed block positions (see BlockPosLong) which should be hidden from the player
     * @param reveal packed block positions which should be shown to the player again
     */
    default void updateHiddenBlocks(PlatformWorld world, long[] hide, long[] reveal) {
    }

    /**
     * Base Finder: sends these chunks to the player again, they pass the packet rewriting with the player's
     * current view. Called from a cull thread, the platform has to hop to the thread it needs.
     * Platforms without Base Finder keep this no-op.
     *
     * @param chunkKeys chunk coordinates packed as {@code (x << 32) | (z & 0xFFFFFFFFL)}
     */
    default void resendBaseFinderChunks(PlatformWorld world, long[] chunkKeys) {
    }

    /**
     * Base Finder: sends all chunks around the player again (protection switched on/off, faked terrain changed).
     */
    default void resendBaseFinderSurroundings(PlatformWorld world) {
    }
}
