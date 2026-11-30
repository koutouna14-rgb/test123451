package de.pianoman911.playerculling.platformpapernms12111;

import de.pianoman911.playerculling.platformcommon.util.BlockPosLong;
import de.pianoman911.playerculling.platformcommon.util.ReflectionUtil;
import de.pianoman911.playerculling.platformpaper.util.ChunkCamouflageHandler;
import io.papermc.paper.antixray.BitStorageReader;
import io.papermc.paper.antixray.BitStorageWriter;
import io.papermc.paper.antixray.ChunkPacketInfo;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.craftbukkit.util.CraftMagicNumbers;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Replaces the configured blocks (chests, beds, ...) inside the chunk packet of a player by the most common plain
 * solid neighbour block, and drops their block entities from the packet. This closes the gap where the real
 * blocks are on the client for one cull cycle after a chunk was sent.
 * <p>
 * It is used by {@link DelegatedChunkPacketBlockController}: {@code shouldModify} and {@code getChunkPacketInfo}
 * are called for one packet right after each other on the same thread (see PlayerChunkSender#sendChunk), which is
 * how the player gets from {@code shouldModify} to {@code modifyBlocks}. The packet is built per player, so
 * changing its buffer in place does not touch the chunk itself or other players' packets.
 * <p>
 * Everything not understood (other thread, unknown palette, no suitable neighbour, ...) just leaves the real block
 * in the packet; the normal block culling pass hides it on the next cycle like before.
 */
@NullMarked
public final class ChunkPacketCamouflage {

    private static final Logger LOGGER = LoggerFactory.getLogger("PlayerCulling");
    private static final int[][] FACES = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {1, 0, 0}, {-1, 0, 0}};

    private static final MethodHandle GET_BLOCK_ENTITIES = ReflectionUtil.getGetter(
            ClientboundLevelChunkPacketData.class, List.class, 0);

    private final ChunkCamouflageHandler handler;
    private final boolean[] targetStates = new boolean[Block.BLOCK_STATE_REGISTRY.size()];
    private final ThreadLocal<@Nullable ServerPlayer> pendingPlayer = new ThreadLocal<>();

    // BlockEntityInfo: the first int is packedXZ ((x & 15) << 4 | (z & 15)), the second one is y
    private @Nullable MethodHandle blockEntityPackedXz;
    private @Nullable MethodHandle blockEntityY;
    private boolean warned;

    public ChunkPacketCamouflage(Set<Material> targets, ChunkCamouflageHandler handler) {
        this.handler = handler;
        for (Material material : targets) {
            if (!material.isBlock()) {
                continue;
            }
            Block block = CraftMagicNumbers.getBlock(material);
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                this.targetStates[Block.BLOCK_STATE_REGISTRY.getId(state)] = true;
            }
        }
        this.resolveBlockEntityAccessors(); // fail now, not while sending chunks
    }

    private void resolveBlockEntityAccessors() {
        Class<?> infoClass = null;
        for (Class<?> inner : ClientboundLevelChunkPacketData.class.getDeclaredClasses()) {
            if (inner.getSimpleName().equals("BlockEntityInfo")) {
                infoClass = inner;
                break;
            }
        }
        if (infoClass == null) {
            throw new IllegalStateException("Can't find BlockEntityInfo");
        }
        int found = 0;
        for (Field field : infoClass.getDeclaredFields()) {
            if (field.getType() != int.class || java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            if (found == 0) {
                this.blockEntityPackedXz = ReflectionUtil.getGetter(field);
            } else if (found == 1) {
                this.blockEntityY = ReflectionUtil.getGetter(field);
            }
            found++;
        }
        if (found != 2) {
            throw new IllegalStateException("Unexpected BlockEntityInfo layout (" + found + " int fields)");
        }
    }

    // ---------------------------------------------------------------- hooks

    /**
     * @return whether this packet should be camouflaged, remembers the player for {@link #createInfo}
     */
    public boolean prepare(ServerPlayer player, LevelChunk chunk) {
        this.pendingPlayer.remove();
        if (!Bukkit.isPrimaryThread()) {
            return false; // the chunk sections must not change while they are read
        }
        if (!this.handler.shouldCamouflage(player.getUUID(), chunk.getLevel().getWorld())) {
            return false;
        }
        for (LevelChunkSection section : chunk.getSections()) {
            if (!section.hasOnlyAir() && section.maybeHas(this::isTarget)) {
                this.pendingPlayer.set(player);
                return true;
            }
        }
        return false;
    }

    public @Nullable ChunkPacketInfo<BlockState> createInfo(ClientboundLevelChunkWithLightPacket packet, LevelChunk chunk) {
        ServerPlayer player = this.pendingPlayer.get();
        this.pendingPlayer.remove();
        if (player == null) {
            return null;
        }
        return new Info(packet, chunk, player);
    }

    public void apply(ClientboundLevelChunkWithLightPacket packet, Info info) {
        try {
            if (Bukkit.isPrimaryThread()) {
                this.camouflage(packet, info);
            }
        } catch (Throwable throwable) {
            // the packet is only valid for sending when it is marked ready, so always get there
            if (!this.warned) {
                this.warned = true;
                LOGGER.error("Chunk packet camouflage failed, sending the real chunk", throwable);
            }
        } finally {
            packet.setReady(true);
        }
    }

    // ---------------------------------------------------------------- implementation

    private boolean isTarget(BlockState state) {
        return this.targetStates[Block.BLOCK_STATE_REGISTRY.getId(state)];
    }

    /**
     * A plain solid block which looks the same from every side and can't be interacted with.
     */
    private boolean isCamouflageBlock(BlockState state) {
        Block block = state.getBlock();
        return state.canOcclude()
                && !(block instanceof EntityBlock)
                && !(block instanceof FallingBlock)
                && block != Blocks.BEDROCK
                && !this.isTarget(state);
    }

    @SuppressWarnings("unchecked")
    private void camouflage(ClientboundLevelChunkWithLightPacket packet, Info info) throws Throwable {
        LevelChunk chunk = info.getChunk();
        Level level = chunk.getLevel();
        ServerPlayer player = info.player;
        byte[] buffer = info.getBuffer();
        if (buffer == null) {
            return;
        }

        ChunkPos chunkPos = chunk.getPos();
        int baseX = chunkPos.getMinBlockX();
        int baseZ = chunkPos.getMinBlockZ();
        int minSectionY = chunk.getMinSectionY();
        double minHide = this.handler.minHideDistance();
        double minHideSq = minHide * minHide;
        double px = player.getX();
        double py = player.getEyeY();
        double pz = player.getZ();

        LevelChunkSection[] sections = chunk.getSections();
        BitStorageReader reader = new BitStorageReader();
        BitStorageWriter writer = new BitStorageWriter();
        reader.setBuffer(buffer);
        writer.setBuffer(buffer);
        LongArrayList hidden = new LongArrayList();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState[] candidates = new BlockState[6];
        int[] counts = new int[6];

        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            LevelChunkSection section = sections[sectionIndex];
            if (!info.isWritten(sectionIndex) // single value palette, nothing to rewrite
                    || section.hasOnlyAir()
                    || !section.maybeHas(this::isTarget)) {
                continue;
            }
            Palette<BlockState> palette = info.getPalette(sectionIndex);
            boolean global = palette instanceof GlobalPalette;
            int paletteSize = global ? 0 : palette.getSize();

            // which palette ids are targets, and which palette id a camouflage state has (-1 = not in palette)
            boolean[] targetIds = null;
            if (!global) {
                targetIds = new boolean[paletteSize];
                boolean any = false;
                for (int id = 0; id < paletteSize; id++) {
                    BlockState value = palette.valueFor(id);
                    if (value != null && this.isTarget(value)) {
                        targetIds[id] = true;
                        any = true;
                    }
                }
                if (!any) {
                    continue;
                }
            }
            Map<BlockState, Integer> idCache = new IdentityHashMap<>();
            Integer fallbackId = null; // a camouflage state from the palette itself, for blocks without a neighbour

            int bits = info.getBits(sectionIndex);
            int index = info.getIndex(sectionIndex);
            reader.setBits(bits);
            reader.setIndex(index);
            writer.setBits(bits);
            writer.setIndex(index);

            int sectionMinY = (sectionIndex + minSectionY) << 4;
            for (int i = 0; i < 4096; i++) {
                int id = reader.read();
                boolean isTarget = global ? this.targetStates[id] : (id < paletteSize && targetIds[id]);
                if (!isTarget) {
                    writer.skip();
                    continue;
                }
                int x = i & 15;
                int z = (i >> 4) & 15;
                int y = i >> 8;
                int blockX = baseX + x;
                int blockY = sectionMinY + y;
                int blockZ = baseZ + z;

                double dx = blockX + 0.5d - px;
                double dy = blockY + 0.5d - py;
                double dz = blockZ + 0.5d - pz;
                if (dx * dx + dy * dy + dz * dz < minHideSq) {
                    writer.skip(); // too close, never hidden
                    continue;
                }

                // most common plain solid neighbour (ties: the first of down, up, north, south, east, west)
                int found = 0;
                for (int[] face : FACES) {
                    int nx = blockX + face[0];
                    int ny = blockY + face[1];
                    int nz = blockZ + face[2];
                    LevelChunk neighbourChunk = (nx >> 4) == chunkPos.x && (nz >> 4) == chunkPos.z
                            ? chunk : level.getChunkIfLoaded(nx >> 4, nz >> 4);
                    if (neighbourChunk == null || ny < level.getMinY() || ny >= level.getMaxY()) {
                        continue;
                    }
                    BlockState neighbour = neighbourChunk.getBlockState(pos.set(nx, ny, nz));
                    if (!this.isCamouflageBlock(neighbour)) {
                        continue;
                    }
                    int slot = -1;
                    for (int c = 0; c < found; c++) {
                        if (candidates[c] == neighbour) {
                            slot = c;
                            break;
                        }
                    }
                    if (slot == -1) {
                        slot = found++;
                        candidates[slot] = neighbour;
                        counts[slot] = 0;
                    }
                    counts[slot]++;
                }

                // best candidate which exists in this section's palette (never add entries to the live palette)
                int newId = -1;
                while (found > 0 && newId == -1) {
                    int best = 0;
                    for (int c = 1; c < found; c++) {
                        if (counts[c] > counts[best]) {
                            best = c;
                        }
                    }
                    newId = this.idOf(palette, global, paletteSize, idCache, candidates[best]);
                    candidates[best] = candidates[found - 1];
                    counts[best] = counts[found - 1];
                    found--;
                }
                if (newId == -1 && !global) {
                    if (fallbackId == null) {
                        fallbackId = -1;
                        for (int p = 0; p < paletteSize; p++) {
                            BlockState value = palette.valueFor(p);
                            if (value != null && this.isCamouflageBlock(value)) {
                                fallbackId = p;
                                break;
                            }
                        }
                    }
                    newId = fallbackId;
                }
                if (newId == -1) {
                    writer.skip(); // nothing suitable, the real block stays
                    continue;
                }
                writer.write(newId);
                hidden.add(BlockPosLong.pack(blockX, blockY, blockZ));
            }
            writer.flush();
        }

        if (hidden.isEmpty()) {
            return;
        }

        // drop the block entities of the replaced blocks, the client would learn their positions from them
        LongOpenHashSet removed = new LongOpenHashSet(hidden.size());
        for (long packed : hidden) {
            int packedXz = ((BlockPosLong.x(packed) & 15) << 4) | (BlockPosLong.z(packed) & 15);
            removed.add(((long) packedXz << 32) | (BlockPosLong.y(packed) & 0xFFFFFFFFL));
        }
        List<Object> blockEntities = (List<Object>) (List<?>) GET_BLOCK_ENTITIES.invoke(packet.getChunkData());
        MethodHandle packedXzGetter = this.blockEntityPackedXz;
        MethodHandle yGetter = this.blockEntityY;
        blockEntities.removeIf(entry -> {
            try {
                int packedXz = (int) packedXzGetter.invoke(entry);
                int y = (int) yGetter.invoke(entry);
                return removed.contains(((long) packedXz << 32) | (y & 0xFFFFFFFFL));
            } catch (Throwable throwable) {
                throw new IllegalStateException(throwable);
            }
        });

        this.handler.onChunkCamouflaged(player.getUUID(), level.getWorld(),
                chunkPos.x, chunkPos.z, hidden.toLongArray());
    }

    /**
     * @return the id of the state in the packet's palette, or -1 if the palette doesn't contain it
     */
    private int idOf(Palette<BlockState> palette, boolean global, int paletteSize,
                     Map<BlockState, Integer> cache, BlockState state) {
        if (global) {
            return Block.BLOCK_STATE_REGISTRY.getId(state); // the global palette contains every state
        }
        Integer cached = cache.get(state);
        if (cached != null) {
            return cached;
        }
        int result = -1;
        for (int id = 0; id < paletteSize; id++) {
            if (palette.valueFor(id) == state) {
                result = id;
                break;
            }
        }
        cache.put(state, result);
        return result;
    }

    /**
     * Carries the player from {@code getChunkPacketInfo} to {@code modifyBlocks}.
     */
    public static final class Info extends ChunkPacketInfo<BlockState> {

        private final ServerPlayer player;

        private Info(ClientboundLevelChunkWithLightPacket packet, LevelChunk chunk, ServerPlayer player) {
            super(packet, chunk);
            this.player = player;
        }
    }
}
