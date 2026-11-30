package de.pianoman911.playerculling.platformcommon.config;

import de.pianoman911.playerculling.platformcommon.util.WaypointMode;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.NullUnmarked;
import org.spongepowered.configurate.objectmapping.ConfigSerializable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@ConfigSerializable
@NullUnmarked
public final class PlayerCullingConfig {

    public int configVersion = 1;
    public Scheduler scheduler = new Scheduler();
    public Culling culling = new Culling();
    public Updater updater = new Updater();
    public WaypointMode waypointMode = WaypointMode.HIDDEN;

    @ConfigSerializable
    public final static class Scheduler {

        public int maxThreads = Runtime.getRuntime().availableProcessors() / 3;
        public int cleanupInterval = 30; // sec
        public int containerTtl = 30; // sec
        public int maxCullTime = 45; // ms
        public double maxTransferFactor = 0.7;
        public double maxMergeFactor = 0.5;

        public long getMaxCullTimeNs() {
            return this.maxCullTime * 1_000_000L;
        }

        public long getCleanupIntervalMs() {
            return this.cleanupInterval * 1_000L;
        }

        public long getContainerTtlMs() {
            return this.containerTtl * 1_000L;
        }

        public double getMaxTransferNs() {
            return this.maxTransferFactor * this.getMaxCullTimeNs();
        }

        public double getMaxMergeNs() {
            return this.maxMergeFactor * this.getMaxCullTimeNs();
        }
    }

    @ConfigSerializable
    public final static class Culling {

        public double nametagVisibilityDistance = 64; // blocks
        public Set<Key> blacklistedWorlds = Set.of();
        /**
         * Non-player entity types which should be culled like players, e.g. {@code minecraft:villager}.
         * Only applied by the Paper 1.21.11 implementation. Changes need a server restart to apply to
         * entities which are already loaded.
         */
        public Set<Key> entityTypes = Set.of(
                Key.key("minecraft:villager"), Key.key("minecraft:wandering_trader"), Key.key("minecraft:iron_golem"),
                Key.key("minecraft:chest_minecart"), Key.key("minecraft:hopper_minecart"));
        /**
         * Block culling (block ESP protection), see {@link Blocks}. Paper only, not on Folia.
         */
        public Blocks blocks = new Blocks();
        /**
         * Also cull item frames, glow item frames and paintings (hanging entities) like the configured
         * entity types. Only applied by the Paper 1.21.11 implementation. Needs a server restart.
         */
        public boolean hangingEntities = true;
        /**
         * Anti-FreeCam, base finder protection, terrain protection and F3 pie chart protection.
         * Paper 1.21.11 only. Off by default.
         */
        public Freecam freecam = new Freecam();

        private transient volatile Set<String> entityTypeNames;

        public double getNametagVisibilityDistanceSquared() {
            return this.nametagVisibilityDistance * this.nametagVisibilityDistance;
        }

        /**
         * @param typeKey the registry key of an entity type as a string, e.g. {@code minecraft:villager}
         */
        public boolean isCullableEntityType(String typeKey) {
            if (this.hangingEntities && isHangingEntityType(typeKey)) {
                return true;
            }
            Set<String> names = this.entityTypeNames;
            if (names == null) {
                names = new HashSet<>(this.entityTypes.size());
                for (Key key : this.entityTypes) {
                    names.add(key.asString());
                }
                this.entityTypeNames = names;
            }
            return names.contains(typeKey);
        }
    }

    public static boolean isHangingEntityType(String typeKey) {
        return "minecraft:item_frame".equals(typeKey) || "minecraft:glow_item_frame".equals(typeKey)
                || "minecraft:painting".equals(typeKey);
    }

    @ConfigSerializable
    public final static class Freecam {

        public boolean enabled = false;
        /** Everything below this Y is hidden from players on the surface (feet Y &gt;= this). */
        public int protectionY = 60;
        /** Below this feet Y the protection is always off (players deep underground see everything). */
        public int deepDeactivationY = 0;
        /** Hidden area is filled up to this Y (camouflage band). */
        public int ceilingY = 52;
        /** Y at and below which the world is a hard stone floor (void). */
        public int voidY = -64;
        /** Between deepDeactivationY and protectionY: protection stays on while looking up / open path to the surface. */
        public boolean raycastActivation = true;
        /** Blocks around the player which are always real. */
        public int revealRadius = 6;
        /**
         * Base Finder reveal, see {@code OcclusionReveal}: it is computed on the cull threads with the occlusion
         * raycaster. Only open cells with a line of sight from the first person camera or one of the third
         * person cameras are real, everything else of the hidden range stays masked.
         * Max distance (per axis, in blocks) of revealed cells from the player.
         */
        public int revealMaxDistance = 24;
        /** Budget of revealed cells per pass. The pass stops early when it is used up. */
        public int revealMaxCells = 2500;
        /** A revealed cell is masked again only after it was not visible this many passes in a row. 1 = immediately. */
        public int revealHideDelayCycles = 3;
        /** Also check the two third person cameras (F5), like the player culling does. */
        public boolean revealThirdPerson = true;
        /** Skip the pass while the eye did not move and nothing around changed. */
        public boolean revealSkipWhenStill = true;
        /** Ticks the area stays revealed after the player left it. */
        public int revealGraceTicks = 40;
        /** Fill hidden areas with rock copied from the surrounding terrain instead of air. */
        public boolean smartFill = true;
        /** Sections around a band sampled for the fill palette. */
        public int sampleRadiusSections = 1;
        public int maxPaletteSize = 6;
        public String fallbackBlock = "minecraft:stone";
        /** Stops chunk finder / sus chunk modules: hidden block updates, light, palettes, giveaway blocks. */
        public boolean baseFinderProtection = true;
        /** Fake the surface above a player sealed in a cave on join / teleport. Needs smartFill. Overworld only. */
        public boolean terrainProtection = true;
        /** F3 pie chart protection: no block entities, block events, effects, particles, entity spawns in hidden areas. */
        public boolean pieChartProtection = true;
        public Set<String> worlds = new HashSet<>(Set.of("world"));
    }

    @ConfigSerializable
    public final static class Blocks {

        public boolean enabled = true;
        /**
         * Blocks closer than this (in blocks) to the viewer's eyes are never hidden,
         * prevents client side collision glitches. Set to 0 to disable.
         */
        public int minHideDistance = 4;
        /**
         * Blocks farther away than this (in blocks) are not processed. Also capped by the player's view distance.
         */
        public int maxDistance = 128;
        /**
         * Skip the block pass while the viewer's eye did not move (and nothing around changed).
         */
        public boolean skipWhenStill = true;
        /**
         * Also hide signs (all sign and hanging sign blocks, standing and wall) like the configured types,
         * without listing them in {@link #types}.
         */
        public boolean signs = true;
        /**
         * Instead of air, send the most common plain solid block around the hidden block (stone, deepslate,
         * dirt, ...), so the hidden block doesn't leave a visible hole. Falls back to air if nothing fits.
         */
        public boolean camouflage = true;
        /**
         * Also camouflage the configured blocks inside the chunk packet itself, so a client never receives the real
         * chests/beds/... of a chunk, not even for the first cull cycle. Needs {@link #camouflage}, Paper 1.21.11 and
         * Paper's own anti-xray turned off. Blocks which are visible are revealed again right after the chunk was
         * sent. Changes need a server restart.
         */
        public boolean chunkPacketCamouflage = false;
        /**
         * A visible block is only hidden after it was not visible in this many processed cycles in a row.
         * Revealing is always immediate. Prevents flickering when a block is on the edge of visibility.
         * 1 = hide immediately.
         */
        public int hideDelayCycles = 3;
        /**
         * Third person camera positions are only checked for blocks closer than this (in blocks),
         * farther blocks are only checked from the first person camera. 0 = always check all cameras.
         */
        public int thirdPersonDistance = 0;
        /**
         * Blocks farther away than this (in blocks) are only updated every {@link #farUpdateInterval} cycles.
         */
        public int farDistance = 48;
        /**
         * Update interval (in cycles) for blocks beyond {@link #farDistance}. 1 = every cycle.
         */
        public int farUpdateInterval = 3;
        /**
         * Block types to hide while they are occluded. Entries are block ids like {@code minecraft:chest}
         * or block tags prefixed with {@code #}, like {@code #minecraft:beds}.
         * Changes need a server restart.
         */
        public List<String> types = new ArrayList<>(List.of(
                // storage
                "minecraft:chest", "minecraft:trapped_chest", "minecraft:ender_chest", "minecraft:barrel",
                "#minecraft:shulker_boxes",
                // beds
                "#minecraft:beds",
                // workstations
                "minecraft:crafting_table", "minecraft:crafter", "minecraft:smithing_table",
                "minecraft:cartography_table", "minecraft:fletching_table", "minecraft:loom",
                "minecraft:stonecutter", "minecraft:grindstone", "minecraft:enchanting_table",
                "minecraft:lectern", "minecraft:brewing_stand", "minecraft:furnace",
                "minecraft:blast_furnace", "minecraft:smoker", "#minecraft:anvil",
                // logistics / base giveaways
                "minecraft:hopper", "minecraft:dropper", "minecraft:dispenser", "minecraft:composter",
                "minecraft:beacon", "minecraft:jukebox", "minecraft:spawner", "minecraft:decorated_pot",
                "#minecraft:fences"
        ));

        public int getMinHideDistanceSquared() {
            return this.minHideDistance * this.minHideDistance;
        }
    }

    @ConfigSerializable
    public final static class Updater {

        public boolean enabled = true;
        public boolean notifyAdmins = true;
        public int intervalHours = 24; // hours

        public long getIntervalMs() {
            return this.intervalHours * 3_600_000L; // 60min * 60sec * 1000ms
        }
    }
}
