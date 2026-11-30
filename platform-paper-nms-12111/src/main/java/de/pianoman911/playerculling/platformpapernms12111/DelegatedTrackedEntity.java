package de.pianoman911.playerculling.platformpapernms12111;

import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import com.destroystokyo.paper.util.SneakyThrow;
import de.pianoman911.playerculling.core.culling.CullPlayer;
import de.pianoman911.playerculling.core.culling.CullShip;
import de.pianoman911.playerculling.platformcommon.config.PlayerCullingConfig;
import de.pianoman911.playerculling.platformcommon.util.ForwardedInt2ObjectMap;
import de.pianoman911.playerculling.platformcommon.util.ReflectionUtil;
import de.pianoman911.playerculling.platformpaper.platform.PaperPlatform;
import de.pianoman911.playerculling.platformpaper.platform.PaperWorld;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spigotmc.AsyncCatcher;

import java.lang.invoke.MethodHandle;
import java.util.Set;

@SuppressWarnings("UnstableApiUsage")
public final class DelegatedTrackedEntity {

    private static final Logger LOGGER = LoggerFactory.getLogger("PlayerCulling");

    // ChunkMap setter
    private static final MethodHandle SET_ENTITY_MAP = ReflectionUtil.getSetter(ChunkMap.class, Int2ObjectMap.class, 0);

    // TrackedEntity getter
    private static final MethodHandle GET_ENTITY = ReflectionUtil.getGetter(ChunkMap.TrackedEntity.class, Entity.class, 0);
    private static final MethodHandle GET_RANGE = ReflectionUtil.getGetter(ChunkMap.TrackedEntity.class, int.class, 0);
    private static final MethodHandle GET_LAST_SECTION_POS = ReflectionUtil.getGetter(ChunkMap.TrackedEntity.class, SectionPos.class, 0);
    private static final MethodHandle GET_LAST_CHUNK_UPDATE = ReflectionUtil.getGetter(ChunkMap.TrackedEntity.class, long.class, 0);
    private static final MethodHandle GET_LAST_TRACKED_CHUNK = ReflectionUtil.getGetter(ChunkMap.TrackedEntity.class, NearbyPlayers.TrackedChunk.class, 0);

    // TrackedEntity setter
    private static final MethodHandle SET_SERVER_ENTITY = ReflectionUtil.getSetter(ChunkMap.TrackedEntity.class, ServerEntity.class, 0);
    private static final MethodHandle SET_LAST_SECTION_POS = ReflectionUtil.getSetter(ChunkMap.TrackedEntity.class, SectionPos.class, 0);
    private static final MethodHandle SET_SEEN_BY = ReflectionUtil.getSetter(ChunkMap.TrackedEntity.class, Set.class, 0);
    private static final MethodHandle SET_LAST_CHUNK_UPDATE = ReflectionUtil.getSetter(ChunkMap.TrackedEntity.class, long.class, 0);
    private static final MethodHandle SET_LAST_TRACKED_CHUNK = ReflectionUtil.getSetter(ChunkMap.TrackedEntity.class, NearbyPlayers.TrackedChunk.class, 0);

    // ServerEntity getter
    private static final MethodHandle GET_UPDATE_INTERVAL = ReflectionUtil.getGetter(ServerEntity.class, int.class, 3);
    private static final MethodHandle GET_TRACK_DELTA = ReflectionUtil.getGetter(ServerEntity.class, boolean.class, 0);

    private DelegatedTrackedEntity() {
    }

    public static void injectChunkMap(ChunkMap chunkMap, CullShip ship, PaperPlatform platform, World world) {
        try {
            SET_ENTITY_MAP.invoke(chunkMap, new CustomEntityMap(chunkMap, ship, platform, world));
        } catch (Throwable throwable) {
            SneakyThrow.sneaky(throwable);
        }
    }

    public static void uninjectChunkMap(ChunkMap map) {
        if (!(map.entityMap instanceof CustomEntityMap customMap)) {
            return; // not injected
        }
        try {
            customMap.uninject();
            SET_ENTITY_MAP.invoke(map, customMap.getDelegate());
        } catch (Throwable throwable) {
            SneakyThrow.sneaky(throwable);
        }
    }

    public static ChunkMap.TrackedEntity constructDelegate(ChunkMap map, ChunkMap.TrackedEntity entity, CullShip ship) throws Throwable {
        Entity mcEntity = (Entity) GET_ENTITY.invoke(entity);
        if (!(mcEntity instanceof ServerPlayer)) {
            // non-players are only delegated if they are configured to be culled, see CustomEntityMap
            return constructEntityDelegate(map, entity, mcEntity, ship);
        }
        int range = (int) GET_RANGE.invoke(entity);
        int updateInterval = (int) GET_UPDATE_INTERVAL.invoke(entity.serverEntity);
        boolean trackDelta = (boolean) GET_TRACK_DELTA.invoke(entity.serverEntity);

        CullPlayer player = ship.getPlayer(mcEntity.getUUID());
        if (player == null) {
            LOGGER.error("Failed to construct delegated tracked entity for player {} ({}), no CullPlayer found - " +
                            "This is a rare edge case, please report this! PlayerCulling will be disabled for this player.",
                    mcEntity.getScoreboardName(), mcEntity.getUUID());
            return entity;
        }

        // Anonymous class due non-static inner class
        ChunkMap.TrackedEntity delegated = map.new TrackedEntity(mcEntity, range, updateInterval, trackDelta) {

            private final CullPlayer cullPlayer = player;
            private final MethodHandle getCullPlayer = ReflectionUtil.getGetter(this.getClass(), CullPlayer.class, 0);

            @Override
            public void updatePlayer(@NotNull ServerPlayer player) {
                AsyncCatcher.catchOp("player tracker update");
                if (player == mcEntity) {
                    return;
                }
                ChunkMap.TrackedEntity trackedPlayer = player.moonrise$getTrackedEntity();
                if (!this.getClass().isInstance(trackedPlayer)) {
                    // not a delegated entity, skip
                    super.updatePlayer(player);
                    return;
                }
                try {
                    CullPlayer cullPlayer = (CullPlayer) this.getCullPlayer.invoke(trackedPlayer);

                    // check if player culling allows seeing this player
                    if (!cullPlayer.isHidden(mcEntity.getUUID())) {
                        // not culled, delegate
                        super.updatePlayer(player);
                    } else if (this.seenBy.remove(player.connection)) {
                        this.serverEntity.removePairing(player);
                    }
                } catch (Throwable throwable) {
                    SneakyThrow.sneaky(throwable);
                }
            }
        };
        copyState(delegated, entity);
        return delegated;
    }

    // Delegate for non-player entities (like villagers), they are hidden from players
    // which have them in their hidden set
    private static ChunkMap.TrackedEntity constructEntityDelegate(ChunkMap map, ChunkMap.TrackedEntity entity,
                                                                  Entity mcEntity, CullShip ship) throws Throwable {
        int range = (int) GET_RANGE.invoke(entity);
        int updateInterval = (int) GET_UPDATE_INTERVAL.invoke(entity.serverEntity);
        boolean trackDelta = (boolean) GET_TRACK_DELTA.invoke(entity.serverEntity);

        // Anonymous class due non-static inner class
        ChunkMap.TrackedEntity delegated = map.new TrackedEntity(mcEntity, range, updateInterval, trackDelta) {

            @Override
            public void updatePlayer(@NotNull ServerPlayer viewer) {
                AsyncCatcher.catchOp("entity tracker update");
                CullPlayer viewerCull = ship.getPlayer(viewer.getUUID());

                // check if player culling allows seeing this entity
                if (viewerCull == null || !viewerCull.isHidden(mcEntity.getUUID())) {
                    // not culled, delegate
                    super.updatePlayer(viewer);
                } else if (this.seenBy.remove(viewer.connection)) {
                    this.serverEntity.removePairing(viewer);
                }
            }
        };
        copyState(delegated, entity);
        return delegated;
    }

    // copy over fields from the original tracked entity
    private static void copyState(ChunkMap.TrackedEntity delegated, ChunkMap.TrackedEntity entity) throws Throwable {
        SET_SERVER_ENTITY.invoke(delegated, entity.serverEntity);
        SET_LAST_SECTION_POS.invoke(delegated, GET_LAST_SECTION_POS.invoke(entity));
        SET_SEEN_BY.invoke(delegated, entity.seenBy);
        SET_LAST_CHUNK_UPDATE.invoke(delegated, GET_LAST_CHUNK_UPDATE.invoke(entity));
        SET_LAST_TRACKED_CHUNK.invoke(delegated, GET_LAST_TRACKED_CHUNK.invoke(entity));
    }

    // Custom entity map for injecting the custom tracked entity only for players
    // and for the non-player entity types which are configured to be culled
    private static final class CustomEntityMap extends ForwardedInt2ObjectMap<ChunkMap.TrackedEntity> {

        private final Int2ObjectMap<ChunkMap.TrackedEntity> uninjectedMap = new Int2ObjectOpenHashMap<>();
        // inserts which wait until moonrise has fully initialized the tracked entity
        private final Int2ObjectMap<ChunkMap.TrackedEntity> pending = new Int2ObjectOpenHashMap<>();
        private final ChunkMap chunkMap;
        private final CullShip ship;
        private final PaperPlatform platform;
        private final World world;
        private @Nullable PaperWorld paperWorld; // lazy, the world is still being constructed while we get injected

        public CustomEntityMap(ChunkMap chunkMap, CullShip ship, PaperPlatform platform, World world) {
            super(chunkMap.entityMap);
            this.chunkMap = chunkMap;
            this.ship = ship;
            this.platform = platform;
            this.world = world;
        }

        public void uninject() {
            // entities which didn't get delegated yet can be inserted as they are
            this.getDelegate().putAll(this.pending);
            this.pending.clear();

            this.getDelegate().putAll(this.uninjectedMap);
            this.uninjectedMap.clear();
            if (this.paperWorld != null) {
                this.paperWorld.clearCullableEntities();
            }
        }

        private boolean shouldDelegate(Entity mcEntity) {
            if (mcEntity instanceof ServerPlayer) {
                return true;
            }
            PlayerCullingConfig.Culling culling = this.ship.getConfig().getDelegate().culling;
            if (culling.entityTypes.isEmpty() && !culling.hangingEntities) {
                return false; // fast path, no entity types configured
            }
            String typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(mcEntity.getType()).toString();
            return culling.isCullableEntityType(typeKey);
        }

        @Override
        public ChunkMap.TrackedEntity put(int entityId, ChunkMap.TrackedEntity entity) {
            try {
                Entity mcEntity = (Entity) GET_ENTITY.invoke(entity);
                if (!this.shouldDelegate(mcEntity)) {
                    return super.put(entityId, entity);
                }
                // queue insert, wait until moonrise has fully initialized the tracked entity
                return this.pending.put(entityId, entity);
            } catch (Throwable throwable) {
                SneakyThrow.sneaky(throwable);
                throw new AssertionError();
            }
        }

        private void fixInsert() {
            if (this.pending.isEmpty()) {
                return; // no insert queued
            }

            if (this.paperWorld == null) {
                this.paperWorld = this.platform.provideWorld(this.world);
            }
            for (Int2ObjectMap.Entry<ChunkMap.TrackedEntity> entry : this.pending.int2ObjectEntrySet()) {
                int entityId = entry.getIntKey();
                ChunkMap.TrackedEntity original = entry.getValue();
                try {
                    Entity mcEntity = (Entity) GET_ENTITY.invoke(original);
                    // construct delegate which implements player culling
                    ChunkMap.TrackedEntity delegate = constructDelegate(this.chunkMap, original, this.ship);
                    if (delegate != original) {
                        this.uninjectedMap.put(entityId, original);
                        mcEntity.moonrise$setTrackedEntity(delegate);
                        if (!(mcEntity instanceof ServerPlayer)) {
                            this.paperWorld.addCullableEntity(this.platform.provideEntity(mcEntity.getBukkitEntity()));
                        }
                    }
                    super.put(entityId, delegate);
                } catch (Throwable throwable) {
                    LOGGER.error("Failed to inject into entity tracker of entity {}, it won't be culled",
                            entityId, throwable);
                    this.uninjectedMap.remove(entityId);
                    super.put(entityId, original); // keep the entity tracked, just without culling
                }
            }
            this.pending.clear();
        }

        @Override
        public ChunkMap.TrackedEntity get(int key) {
            ChunkMap.TrackedEntity pendingEntity = this.pending.get(key);
            return pendingEntity != null ? pendingEntity : super.get(key);
        }

        @Override
        public boolean containsKey(int key) {
            return this.pending.containsKey(key) || super.containsKey(key);
        }

        @Override
        public ChunkMap.TrackedEntity remove(int key) {
            this.uninjectedMap.remove(key);
            ChunkMap.TrackedEntity pendingEntity = this.pending.remove(key);
            ChunkMap.TrackedEntity removed = super.remove(key);
            if (removed != null) {
                try {
                    Entity mcEntity = (Entity) GET_ENTITY.invoke(removed);
                    if (this.paperWorld != null && !(mcEntity instanceof ServerPlayer)) {
                        this.paperWorld.removeCullableEntity(mcEntity.getUUID());
                    }
                } catch (Throwable throwable) {
                    SneakyThrow.sneaky(throwable);
                }
                return removed;
            }
            // not inserted yet, but the caller still has to remove the entity from its viewers
            return pendingEntity;
        }

        @Override
        @NotNull
        public ObjectCollection<ChunkMap.TrackedEntity> values() {
            this.fixInsert();
            return super.values();
        }
    }
}
