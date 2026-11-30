package de.pianoman911.playerculling.platformcommon.platform.world;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;
import java.util.UUID;
public abstract class PlatformWorld {
  public abstract String getName(); public abstract UUID getWorldId(); public abstract int getBlockCullVersion();
  public abstract int getMinY(); public abstract int getMaxY();
  public boolean isOverworld() { return false; }
  public Vec3d rayTraceBlocks(Vec3d s, Vec3d d, double m) { return null; }
}
