package de.pianoman911.playerculling.platformpaper.platform;

import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformPlayer;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformChunkAccess;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformStructure;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformWorld;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;
import de.pianoman911.playerculling.platformcommon.vector.Vec3i;
import net.kyori.adventure.key.Key;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.generator.structure.GeneratedStructure;
import org.bukkit.util.BoundingBox;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.jspecify.annotations.NullMarked;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

@NullMarked
public class PaperWorld extends PlatformWorld {

    private final World world;
    private final PaperPlatform platform;
    /** Read on the cull threads, so it is taken once here (main thread) instead of asking Bukkit later. */
    private final boolean overworld;

    public PaperWorld(World world, PaperPlatform platform) {
        super(platform);
        this.world = world;
        this.platform = platform;
        this.overworld = world.getEnvironment() == World.Environment.NORMAL;

        // inject into world to listen to block updates and into entity tracker
        this.platform.getNmsAdapter().injectWorld(this.platform, world);
    }

    @Override
    public @Nullable PlatformChunkAccess getChunkAccess(int x, int z) {
        return this.platform.getNmsAdapter().provideChunkAccess(this.platform, this.world, x, z);
    }

    @Override
    public String getName() {
        return this.world.getName();
    }

    @Override
    public java.util.UUID getWorldId() {
        return this.world.getUID();
    }

    @Override
    public Key getKey() {
        return this.world.getKey();
    }

    @Override
    public List<PlatformStructure> getStructures(int chunkX, int chunkZ) {
        if (!this.world.isChunkLoaded(chunkX, chunkZ)) {
            return List.of(); // never load a chunk for a diagnostic command
        }
        List<PlatformStructure> out = new ArrayList<>();
        for (GeneratedStructure structure : this.world.getChunkAt(chunkX, chunkZ).getStructures()) {
            BoundingBox box = structure.getBoundingBox();
            out.add(new PlatformStructure(structure.getStructure().getKey().toString(),
                    (int) Math.floor(box.getMinX()), (int) Math.floor(box.getMinY()), (int) Math.floor(box.getMinZ()),
                    (int) Math.ceil(box.getMaxX()) - 1, (int) Math.ceil(box.getMaxY()) - 1, (int) Math.ceil(box.getMaxZ()) - 1));
        }
        return out;
    }

    @Override
    public boolean isOverworld() {
        return this.overworld;
    }

    @Override
    public int getMinY() {
        return this.world.getMinHeight();
    }

    @Override
    public int getMaxY() {
        return this.world.getMaxHeight();
    }

    @Override
    public int getTrackingDistance() {
        return this.platform.getNmsAdapter().getTrackingDistance(this.world);
    }

    @Override
    public int getTrackingDistance(PlatformPlayer player) {
        return Math.min(player.getTrackingDistance(), this.getTrackingDistance());
    }

    @Override
    protected List<PlatformPlayer> getPlayers0() {
        List<PlatformPlayer> players = new ArrayList<>(this.world.getPlayerCount());
        for (PaperPlayer platformPlayer : this.platform.getPlayers()) {
            Player paperPlayer = platformPlayer.getDelegate();
            if (paperPlayer.isConnected() && paperPlayer.getWorld() == this.world
                    && !platformPlayer.isSpectator() && !platformPlayer.shouldPreventCulling()) {
                players.add(platformPlayer);
            }
        }
        return players;
    }

    @Override
    @Nullable
    public Vec3d rayTraceBlocks(Vec3d start, Vec3d dir, double maxDistance) {
        return this.platform.getNmsAdapter().rayTraceBlocks(this, start, dir, maxDistance);
    }

    @Override
    public void spawnColoredParticle(double x, double y, double z, Color color, float size) {
        int rgb = color.getRGB() & 0x00FFFFFF; // Remove alpha
        // Remove alpha
        Particle.DUST.builder()
                .allPlayers()
                .location(this.world, x, y, z)
                .color(org.bukkit.Color.fromRGB(rgb), size)
                .force(true)
                .spawn();
    }

    @Override
    public String getBlockStateStringOfBlock(Vec3i blockPos) {
        BlockData data = this.world.getBlockAt(blockPos.getX(), blockPos.getY(), blockPos.getZ()).getBlockData();
        return data.getAsString(true);
    }

    public World getWorld() {
        return this.world;
    }
}
