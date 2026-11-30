package de.pianoman911.playerculling.platformcommon.platform.entity;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformWorld;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;
public interface PlatformPlayer {
  PlatformWorld getWorld(); Vec3d getPosition(); Vec3d getEyePosition(); Vec3d getDirection(); double getYaw(); double getPitch();
  default void resendBaseFinderChunks(PlatformWorld world, long[] chunkKeys) {}
  default void resendBaseFinderSurroundings(PlatformWorld world) {}
}
