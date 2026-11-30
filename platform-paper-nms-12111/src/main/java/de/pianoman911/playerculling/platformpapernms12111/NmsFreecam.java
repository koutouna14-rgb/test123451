package de.pianoman911.playerculling.platformpapernms12111;

import de.pianoman911.playerculling.core.freecam.BlockClassifier;
import de.pianoman911.playerculling.core.freecam.ChunkMasker;
import de.pianoman911.playerculling.core.freecam.FreecamParams;
import de.pianoman911.playerculling.core.freecam.FreecamView;
import de.pianoman911.playerculling.core.freecam.HeightmapCodec;
import de.pianoman911.playerculling.core.freecam.LightMasker;
import de.pianoman911.playerculling.platformcommon.config.PlayerCullingConfig;
import de.pianoman911.playerculling.platformcommon.util.ReflectionUtil;
import de.pianoman911.playerculling.platformpaper.freecam.FreecamAccess;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Anti-FreeCam packet rewriting (Paper 1.21.11). Runs on the netty thread of each player, before the packet is encoded.
 * Packets are never changed in place (Paper may share them between players): the chunk, light and section update
 * packets are copied through their own stream codec first.
 * <ul>
 *   <li>chunk packets: hidden range replaced by smart fill, block entities and light of it removed (base finder
 *   protection), faked terrain for sealed players (terrain protection)</li>
 *   <li>block updates, block entity data, block events, level events, destruction, particles and sounds inside
 *   the hidden range are dropped (F3 pie chart / base finder protection)</li>
 * </ul>
 */
@NullMarked
public final class NmsFreecam {

    private static final Logger LOGGER = LoggerFactory.getLogger("PlayerCulling");

    private static final MethodHandle GET_BLOCK_ENTITIES = ReflectionUtil.getGetter(ClientboundLevelChunkPacketData.class, List.class, 0);
    private static final MethodHandle SET_BLOCK_ENTITIES = ReflectionUtil.getSetter(ClientboundLevelChunkPacketData.class, List.class, 0);
    private static final MethodHandle GET_BUFFER = ReflectionUtil.getGetter(ClientboundLevelChunkPacketData.class, byte[].class, 0);
    private static final MethodHandle SET_BUFFER = ReflectionUtil.getSetter(ClientboundLevelChunkPacketData.class, byte[].class, 0);
    private static final MethodHandle GET_HEIGHTMAPS = ReflectionUtil.getGetter(ClientboundLevelChunkPacketData.class, Map.class, 0);
    private static final MethodHandle SET_HEIGHTMAPS = ReflectionUtil.getSetter(ClientboundLevelChunkPacketData.class, Map.class, 0);
    private static final MethodHandle GET_SKY_MASK = ReflectionUtil.getGetter(ClientboundLightUpdatePacketData.class, BitSet.class, 0);
    private static final MethodHandle GET_BLOCK_MASK = ReflectionUtil.getGetter(ClientboundLightUpdatePacketData.class, BitSet.class, 1);
    private static final MethodHandle GET_EMPTY_SKY_MASK = ReflectionUtil.getGetter(ClientboundLightUpdatePacketData.class, BitSet.class, 2);
    private static final MethodHandle GET_EMPTY_BLOCK_MASK = ReflectionUtil.getGetter(ClientboundLightUpdatePacketData.class, BitSet.class, 3);
    private static final MethodHandle GET_SKY_UPDATES = ReflectionUtil.getGetter(ClientboundLightUpdatePacketData.class, List.class, 0);
    private static final MethodHandle SET_SKY_UPDATES = ReflectionUtil.getSetter(ClientboundLightUpdatePacketData.class, List.class, 0);
    private static final MethodHandle GET_BLOCK_UPDATES = ReflectionUtil.getGetter(ClientboundLightUpdatePacketData.class, List.class, 1);
    private static final MethodHandle SET_BLOCK_UPDATES = ReflectionUtil.getSetter(ClientboundLightUpdatePacketData.class, List.class, 1);
    private static final MethodHandle GET_SECTION_STATES = ReflectionUtil.getGetter(ClientboundSectionBlocksUpdatePacket.class, BlockState[].class, 0);

    private final FreecamAccess access;
    private final Classifier classifier = new Classifier();
    private final ChunkMasker masker;
    private final FreecamParams params;
    private final BlockState fillState;
    private final MethodHandle blockEntityPackedXz;
    private final MethodHandle blockEntityY;
    /** Rewritten chunk packets, shared by players with the same view of a chunk (no reveal in it). */
    private record CacheKey(java.util.UUID world, int cx, int cz, boolean active, int terrainFloor) {
    }

    private record CacheEntry(byte[] source, BitSet[] masks, List<byte[]> sky, List<byte[]> block, Object result) {
    }

    private static final int CACHE_SIZE = 384;
    private final Map<CacheKey, CacheEntry> cache = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<CacheKey, CacheEntry> eldest) {
                    return this.size() > CACHE_SIZE;
                }
            });

    private final AtomicBoolean warned = new AtomicBoolean();

    public NmsFreecam(FreecamAccess access) {
        this.access = access;
        PlayerCullingConfig.Freecam c = access.config();
        BlockState fallback = Blocks.STONE.defaultBlockState();
        org.bukkit.Material material = org.bukkit.Material.matchMaterial(c.fallbackBlock);
        if (material != null && material.isBlock() && !material.isAir()) {
            fallback = org.bukkit.craftbukkit.util.CraftMagicNumbers.getBlock(material).defaultBlockState();
        }
        this.fillState = fallback;
        this.params = new FreecamParams(c.ceilingY, c.voidY, c.smartFill, c.maxPaletteSize, Block.BLOCK_STATE_REGISTRY.getId(fallback));
        this.masker = new ChunkMasker(this.classifier, this.params);

        Class<?> infoClass = null;
        for (Class<?> inner : ClientboundLevelChunkPacketData.class.getDeclaredClasses()) {
            if (inner.getSimpleName().equals("BlockEntityInfo")) infoClass = inner;
        }
        if (infoClass == null) throw new IllegalStateException("Can't find BlockEntityInfo");
        MethodHandle[] ints = new MethodHandle[2];
        int found = 0;
        for (Field field : infoClass.getDeclaredFields()) {
            if (field.getType() != int.class || Modifier.isStatic(field.getModifiers())) continue;
            if (found < 2) ints[found] = ReflectionUtil.getGetter(field);
            found++;
        }
        if (found != 2) throw new IllegalStateException("Unexpected BlockEntityInfo layout");
        this.blockEntityPackedXz = ints[0];
        this.blockEntityY = ints[1];
    }

    // ── entry point ──────────────────────────────────────────────────────

    /** Cheap check for the hot path: only these packet types are ever touched. */
    public static boolean isRelevant(Object msg) {
        return msg instanceof ClientboundLevelChunkWithLightPacket || msg instanceof ClientboundBlockUpdatePacket
                || msg instanceof ClientboundSectionBlocksUpdatePacket || msg instanceof ClientboundLightUpdatePacket
                || msg instanceof ClientboundBlockEntityDataPacket || msg instanceof ClientboundBlockEventPacket
                || msg instanceof ClientboundLevelEventPacket || msg instanceof ClientboundBlockDestructionPacket
                || msg instanceof ClientboundLevelParticlesPacket || msg instanceof ClientboundSoundPacket;
    }

    /** @return the packet to send (maybe a copy), or null to drop it */
    public @Nullable Object rewrite(ServerPlayer player, Object msg) {
        try {
            if (msg instanceof ClientboundLevelChunkWithLightPacket p) return this.chunk(player, p);
            FreecamView view = this.view(player);
            if (view == null) return msg;
            // nothing is hidden for this player (not active, no terrain fake): every check below would pass the packet
            if (!view.active && view.terrainFloorY == FreecamView.NO_TERRAIN) return msg;
            PlayerCullingConfig.Freecam c = this.access.config();
            // The fake terrain (Terrain Protection) is always applied to block, section and light updates, the hidden
            // range (Base Finder Protection) only with base-finder-protection: `band` tells which of them counts.
            boolean band = c.baseFinderProtection;
            if (msg instanceof ClientboundBlockUpdatePacket p) {
                BlockPos pos = p.getPos();
                return this.hiddenBlock(view, pos.getX(), pos.getY(), pos.getZ(), band) ? null : msg;
            }
            if (msg instanceof ClientboundSectionBlocksUpdatePacket p) {
                return this.sectionUpdate(player, view, p, band);
            }
            if (msg instanceof ClientboundLightUpdatePacket p) {
                return this.lightUpdate(player, view, p, band);
            }
            if (!c.pieChartProtection) return msg;
            if (msg instanceof ClientboundBlockEntityDataPacket p) return this.hidden(view, p.getPos()) ? null : msg;
            if (msg instanceof ClientboundBlockEventPacket p) return this.hidden(view, p.getPos()) ? null : msg;
            if (msg instanceof ClientboundLevelEventPacket p) return this.hidden(view, p.getPos()) ? null : msg;
            if (msg instanceof ClientboundBlockDestructionPacket p) return this.hidden(view, p.getPos()) ? null : msg;
            if (msg instanceof ClientboundLevelParticlesPacket p) return this.hiddenAt(view, p.getX(), p.getY(), p.getZ()) ? null : msg;
            if (msg instanceof ClientboundSoundPacket p) return this.hiddenAt(view, p.getX(), p.getY(), p.getZ()) ? null : msg;
        } catch (Throwable throwable) {
            // never break the connection: on any problem the packet goes out unchanged
            if (this.warned.compareAndSet(false, true)) {
                LOGGER.error("Anti-FreeCam failed to rewrite a packet, sending it unchanged (logged once)", throwable);
            }
        }
        return msg;
    }

    private @Nullable FreecamView view(ServerPlayer player) {
        FreecamView view = this.access.view(player.getUUID());
        if (view == null || !view.worldId.equals(player.level().getWorld().getUID())) return null;
        return view;
    }

    private boolean hidden(FreecamView view, BlockPos pos) {
        return this.hiddenBlock(view, pos.getX(), pos.getY(), pos.getZ());
    }

    private boolean hiddenAt(FreecamView view, double x, double y, double z) {
        return this.hiddenBlock(view, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
    }

    private boolean hiddenBlock(FreecamView view, int x, int y, int z) {
        return this.hiddenBlock(view, x, y, z, true);
    }

    /** @param band false: only the fake terrain counts as hidden, not the hidden range below ceiling-y */
    private boolean hiddenBlock(FreecamView view, int x, int y, int z, boolean band) {
        if (view.terrainFloorY != FreecamView.NO_TERRAIN && y > view.terrainFloorY) return true;
        return band && view.active && y <= this.params.ceilingY() && !view.isRevealed(x, y, z);
    }

    // ── chunk ────────────────────────────────────────────────────────────

    private Object chunk(ServerPlayer player, ClientboundLevelChunkWithLightPacket original) throws Throwable {
        FreecamView view = this.view(player);
        if (view == null) return original;
        PlayerCullingConfig.Freecam c = this.access.config();
        boolean terrain = view.terrainFloorY != FreecamView.NO_TERRAIN;
        if (!view.active && !terrain) return original;

        ServerLevel level = player.level();
        RegistryAccess registries = level.registryAccess();

        // same view of a chunk without any reveal in it: reuse the rewritten packet of another player
        CacheKey key = null;
        byte[] sourceBytes = null;
        if (!view.touchesChunk(original.getX(), original.getZ())) {
            key = new CacheKey(view.worldId, original.getX(), original.getZ(), view.active, view.terrainFloorY);
            sourceBytes = (byte[]) GET_BUFFER.invoke(original.getChunkData());
            CacheEntry hit = this.cache.get(key);
            if (hit != null && java.util.Arrays.equals(hit.source(), sourceBytes) && this.sameLight(hit, original.getLightData())) {
                return hit.result();
            }
        }
        ClientboundLevelChunkWithLightPacket packet = copy(ClientboundLevelChunkWithLightPacket.STREAM_CODEC, original, registries);
        int cx = packet.getX(), cz = packet.getZ();
        int minY = level.getMinY();
        int sectionCount = level.getSectionsCount();
        ClientboundLevelChunkPacketData data = packet.getChunkData();

        // decode
        PalettedContainerFactory containerFactory = level.palettedContainerFactory();
        byte[] bytes = (byte[]) GET_BUFFER.invoke(data);
        FriendlyByteBuf in = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
        LevelChunkSection[] sections = new LevelChunkSection[sectionCount];
        int[][] ids = new int[sectionCount][];
        int[][] orig = new int[sectionCount][];
        // sections the masking below can change at all: only these need a backup copy and a re-encode
        boolean[] mayChange = new boolean[sectionCount];
        int ceilingY = this.params.ceilingY();
        BlockState lastState = null; // BlockStates are unique instances: remembering the last one skips most registry lookups
        int lastStateId = 0;
        for (int s = 0; s < sectionCount; s++) {
            int secMin = minY + s * 16;
            mayChange[s] = (view.active && secMin <= ceilingY) || (terrain && secMin + 15 > view.terrainFloorY);
            sections[s] = new LevelChunkSection(containerFactory);
            sections[s].read(in);
            if (!sections[s].hasOnlyAir()) {
                int[] arr = new int[4096];
                for (int y = 0; y < 16; y++)
                    for (int z = 0; z < 16; z++)
                        for (int x = 0; x < 16; x++) {
                            BlockState state = sections[s].getBlockState(x, y, z);
                            if (state != lastState) {
                                lastState = state;
                                lastStateId = Block.BLOCK_STATE_REGISTRY.getId(state);
                            }
                            arr[y << 8 | z << 4 | x] = lastStateId;
                        }
                ids[s] = arr;
                if (mayChange[s]) orig[s] = arr.clone();
            }
        }

        // mask
        boolean[] fullyMasked = new boolean[sectionCount]; // light: sections the hidden range replaced completely
        boolean[] fakeMasked = new boolean[sectionCount]; // light: sections with fake terrain in them
        boolean changed = false;
        final int fcx = cx, fcz = cz;
        if (view.active) {
            ChunkMasker.Reveal reveal = view.touchesChunk(fcx, fcz)
                    ? (x, y, z) -> view.isRevealed(fcx * 16 + x, y, fcz * 16 + z)
                    : ChunkMasker.Reveal.NONE; // no per block checks for chunks without any revealed block
            ChunkMasker.Result r = this.masker.mask(ids, minY, minY, this.params.ceilingY(), reveal);
            changed |= r.changed();
            fullyMasked = r.fullyMasked();
        }
        if (terrain) {
            changed |= this.masker.fakeTerrain(ids, minY, view.terrainFloorY);
            // The floor is a multiple of 16 (TerrainSeal#stepFloor), so the section holding floor + 1 has exactly one
            // real row (the floor itself) and 15 fake ones: its light is dropped too, it would still describe the
            // real cave layout above the floor. From there up everything is fake.
            int firstFake = Math.max(0, ((view.terrainFloorY + 1 - minY) >> 4));
            for (int s = firstFake; s < sectionCount; s++) fakeMasked[s] = true;
        }
        if (!changed && !terrain) return original;

        // encode
        int lastNewId = -1;
        BlockState lastNewState = null;
        for (int s = 0; s < sectionCount; s++) {
            if (ids[s] == null || !mayChange[s]) continue; // untouched sections keep their decoded content
            if (orig[s] != null && java.util.Arrays.equals(orig[s], ids[s])) continue; // nothing changed in this one
            for (int i = 0; i < 4096; i++) {
                int a = ids[s][i];
                if (orig[s] != null && orig[s][i] == a) continue;
                if (a != lastNewId) {
                    lastNewId = a;
                    lastNewState = Block.BLOCK_STATE_REGISTRY.byId(a);
                }
                sections[s].setBlockState(i & 15, i >> 8, (i >> 4) & 15, lastNewState, false);
            }
        }
        FriendlyByteBuf out = new FriendlyByteBuf(Unpooled.buffer(bytes.length + 512));
        for (LevelChunkSection section : sections) section.write(out);
        byte[] outBytes = new byte[out.readableBytes()];
        out.readBytes(outBytes);
        SET_BUFFER.invoke(data, outBytes);

        // heightmaps (only the terrain fake can change them)
        if (terrain) {
            @SuppressWarnings("unchecked") Map<Heightmap.Types, long[]> old = (Map<Heightmap.Types, long[]>) GET_HEIGHTMAPS.invoke(data);
            Map<Heightmap.Types, long[]> maps = new HashMap<>();
            long[] packed = HeightmapCodec.pack(HeightmapCodec.compute(ids, this.classifier, false), level.getHeight());
            for (Heightmap.Types type : old.keySet()) maps.put(type, packed);
            SET_HEIGHTMAPS.invoke(data, maps);
        }

        // block entities
        @SuppressWarnings("unchecked") List<Object> entities = (List<Object>) GET_BLOCK_ENTITIES.invoke(data);
        if (c.pieChartProtection || c.baseFinderProtection || terrain) {
            List<Object> kept = new ArrayList<>(entities.size());
            for (Object entry : entities) {
                int packedXz = (int) this.blockEntityPackedXz.invoke(entry);
                int y = (int) this.blockEntityY.invoke(entry);
                int wx = fcx * 16 + (packedXz >> 4 & 15), wz = fcz * 16 + (packedXz & 15);
                if (!this.hiddenBlock(view, wx, y, wz)) kept.add(entry);
            }
            SET_BLOCK_ENTITIES.invoke(data, kept);
        }

        // light
        ClientboundLightUpdatePacketData originalLight = original.getLightData();
        CacheEntry entry = key == null ? null : this.snapshot(sourceBytes, originalLight, packet);
        boolean[] lightMask = new boolean[sectionCount];
        for (int s = 0; s < sectionCount; s++) {
            lightMask[s] = (c.baseFinderProtection && fullyMasked[s]) || fakeMasked[s];
        }
        if (c.baseFinderProtection || terrain) this.maskLight(packet.getLightData(), lightMask);
        if (key != null) this.cache.put(key, entry);
        return packet;
    }

    private CacheEntry snapshot(byte[] source, ClientboundLightUpdatePacketData light, Object result) throws Throwable {
        BitSet[] masks = {(BitSet) ((BitSet) GET_SKY_MASK.invoke(light)).clone(), (BitSet) ((BitSet) GET_BLOCK_MASK.invoke(light)).clone(),
                (BitSet) ((BitSet) GET_EMPTY_SKY_MASK.invoke(light)).clone(), (BitSet) ((BitSet) GET_EMPTY_BLOCK_MASK.invoke(light)).clone()};
        @SuppressWarnings("unchecked") List<byte[]> sky = new ArrayList<>((List<byte[]>) GET_SKY_UPDATES.invoke(light));
        @SuppressWarnings("unchecked") List<byte[]> block = new ArrayList<>((List<byte[]>) GET_BLOCK_UPDATES.invoke(light));
        return new CacheEntry(source, masks, sky, block, result);
    }

    private boolean sameLight(CacheEntry entry, ClientboundLightUpdatePacketData light) throws Throwable {
        if (!entry.masks()[0].equals(GET_SKY_MASK.invoke(light)) || !entry.masks()[1].equals(GET_BLOCK_MASK.invoke(light))
                || !entry.masks()[2].equals(GET_EMPTY_SKY_MASK.invoke(light)) || !entry.masks()[3].equals(GET_EMPTY_BLOCK_MASK.invoke(light))) {
            return false;
        }
        @SuppressWarnings("unchecked") List<byte[]> sky = (List<byte[]>) GET_SKY_UPDATES.invoke(light);
        @SuppressWarnings("unchecked") List<byte[]> block = (List<byte[]>) GET_BLOCK_UPDATES.invoke(light);
        return sameArrays(entry.sky(), sky) && sameArrays(entry.block(), block);
    }

    private static boolean sameArrays(List<byte[]> a, List<byte[]> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!java.util.Arrays.equals(a.get(i), b.get(i))) return false;
        }
        return true;
    }

    private void maskLight(ClientboundLightUpdatePacketData light, boolean[] fullyMasked) throws Throwable {
        BitSet sky = (BitSet) GET_SKY_MASK.invoke(light), block = (BitSet) GET_BLOCK_MASK.invoke(light);
        BitSet emptySky = (BitSet) GET_EMPTY_SKY_MASK.invoke(light), emptyBlock = (BitSet) GET_EMPTY_BLOCK_MASK.invoke(light);
        @SuppressWarnings("unchecked") List<byte[]> skyArrays = (List<byte[]>) GET_SKY_UPDATES.invoke(light);
        @SuppressWarnings("unchecked") List<byte[]> blockArrays = (List<byte[]>) GET_BLOCK_UPDATES.invoke(light);
        SET_SKY_UPDATES.invoke(light, LightMasker.mask(sky, emptySky, skyArrays, fullyMasked));
        SET_BLOCK_UPDATES.invoke(light, LightMasker.mask(block, emptyBlock, blockArrays, fullyMasked));
    }

    // ── light only / section updates ─────────────────────────────────────

    private @Nullable Object lightUpdate(ServerPlayer player, FreecamView view, ClientboundLightUpdatePacket original,
                                         boolean band) throws Throwable {
        boolean fake = view.terrainFloorY != FreecamView.NO_TERRAIN;
        boolean useBand = band && view.active;
        if (!useBand && !fake) return original;
        ServerLevel level = player.level();
        int minY = level.getMinY(), sectionCount = level.getSectionsCount();
        boolean[] masked = new boolean[sectionCount];
        boolean any = false;
        for (int s = 0; s < sectionCount; s++) {
            int top = minY + s * 16 + 15;
            boolean hide = (useBand && top <= this.params.ceilingY()
                    && !view.touchesSection(original.getX(), original.getZ(), (minY >> 4) + s))
                    || (fake && top > view.terrainFloorY); // same sections as the chunk packet drops
            if (hide) {
                masked[s] = true;
                any = true;
            }
        }
        if (!any) return original;
        ClientboundLightUpdatePacket packet = copy(ClientboundLightUpdatePacket.STREAM_CODEC, original, level.registryAccess());
        ClientboundLightUpdatePacketData light = packet.getLightData();
        this.maskLight(light, masked);
        BitSet sky = (BitSet) GET_SKY_MASK.invoke(light), block = (BitSet) GET_BLOCK_MASK.invoke(light);
        BitSet es = (BitSet) GET_EMPTY_SKY_MASK.invoke(light), eb = (BitSet) GET_EMPTY_BLOCK_MASK.invoke(light);
        // nothing left that the client would learn from: drop it. (Empty masks we added are only "set to zero")
        boolean onlyOurEmpties = sky.isEmpty() && block.isEmpty();
        if (onlyOurEmpties) {
            BitSet leftover = (BitSet) es.clone();
            leftover.or(eb);
            for (int s = 0; s < sectionCount; s++) if (masked[s]) leftover.clear(s + 1);
            if (leftover.isEmpty()) return null;
        }
        return packet;
    }

    private @Nullable Object sectionUpdate(ServerPlayer player, FreecamView view, ClientboundSectionBlocksUpdatePacket original,
                                           boolean band) throws Throwable {
        // the coordinates are read inside the callback (the position object is reused by the packet): no copies
        BitSet hide = new BitSet();
        int[] counts = new int[2]; // entries, hidden entries
        original.runUpdates((pos, state) -> {
            int i = counts[0]++;
            if (this.hiddenBlock(view, pos.getX(), pos.getY(), pos.getZ(), band)) {
                hide.set(i);
                counts[1]++;
            }
        });
        int total = counts[0], hiddenCount = counts[1];
        if (hiddenCount == 0) return original;
        if (hiddenCount == total) return null;
        // mixed: send the real state only for visible entries, hidden ones get the fill block
        ClientboundSectionBlocksUpdatePacket packet = copy(ClientboundSectionBlocksUpdatePacket.STREAM_CODEC, original, player.level().registryAccess());
        BlockState[] states = (BlockState[]) GET_SECTION_STATES.invoke(packet);
        for (int i = 0; i < total && i < states.length; i++) {
            if (hide.get(i)) states[i] = this.fillState;
        }
        return packet;
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /** Resends a chunk to the player, it is rewritten on the way out. */
    public static void resend(ServerPlayer player, int cx, int cz) {
        ServerLevel level = player.level();
        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
        if (chunk == null) return;
        player.connection.send(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null));
    }

    private static <T extends Packet<?>> T copy(StreamCodec<? super RegistryFriendlyByteBuf, T> codec, T packet, RegistryAccess registries) {
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), registries);
        try {
            codec.encode(buf, packet);
            return codec.decode(buf);
        } finally {
            buf.release();
        }
    }

    /** Block state classification for the pure masking code. */
    private static final class Classifier implements BlockClassifier {

        private static final Set<Block> ROCK = Set.of(
                Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.DEEPSLATE, Blocks.TUFF,
                Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.GRAVEL, Blocks.SAND, Blocks.RED_SAND, Blocks.SANDSTONE,
                Blocks.RED_SANDSTONE, Blocks.CLAY, Blocks.TERRACOTTA, Blocks.MUD, Blocks.GRASS_BLOCK, Blocks.PODZOL);

        private final int airId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState());
        private final byte[] air = new byte[Block.BLOCK_STATE_REGISTRY.size()];
        private final byte[] nonRoof = new byte[Block.BLOCK_STATE_REGISTRY.size()];
        private final byte[] fillable = new byte[Block.BLOCK_STATE_REGISTRY.size()];

        @Override
        public int airId() {
            return this.airId;
        }

        @Override
        public boolean isAir(int id) {
            byte v = this.air[id];
            if (v == 0) {
                v = Block.BLOCK_STATE_REGISTRY.byId(id).isAir() ? (byte) 1 : (byte) 2;
                this.air[id] = v;
            }
            return v == 1;
        }

        @Override
        public boolean isNonRoof(int id) {
            byte v = this.nonRoof[id];
            if (v == 0) {
                BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
                boolean nr = state.isAir() || state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
                v = nr ? (byte) 1 : (byte) 2;
                this.nonRoof[id] = v;
            }
            return v == 1;
        }

        @Override
        public boolean isFillable(int id) {
            byte v = this.fillable[id];
            if (v == 0) {
                BlockState state = Block.BLOCK_STATE_REGISTRY.byId(id);
                boolean ok = ROCK.contains(state.getBlock());
                // rotated deepslate is a giveaway (only worldgen-less structures have it)
                if (ok && state.hasProperty(BlockStateProperties.AXIS)
                        && state.getValue(BlockStateProperties.AXIS) != net.minecraft.core.Direction.Axis.Y) {
                    ok = false;
                }
                v = ok ? (byte) 1 : (byte) 2;
                this.fillable[id] = v;
            }
            return v == 1;
        }
    }
}
