# Anti-FreeCam + Signs / Paintings / Item Frames - Knowledge Base

Everything added to this PlayerCulling fork in this change. Paper 1.21.11 only (`platform-paper-nms-12111`).

**Status: NOT compiled against Paper.** Only the pure logic in `core/` (`freecam/` package and `BaseFinderCuller`) has automated
tests (javac, see section 7). The Paper side (`FreecamManager`, `PaperWorld`, `NmsFreecam`) was only checked for syntax.
Terrain Protection was reworked onto the occlusion system, see section 12 (this section 12 is the current reference; where an older
section below disagrees, section 12 wins).
Test on a staging server before production. Anti-FreeCam is **off by default**.

## 1. What was added

| Feature | Default | Config |
|---|---|---|
| Signs culled like other blocks | on | `culling.blocks.signs` |
| Item frames, glow item frames, paintings culled like entities | on | `culling.hanging-entities` |
| Anti-FreeCam (hide below a Y level on the surface) | off | `culling.freecam.enabled` |
| Smart Fill | on (inside freecam) | `freecam.smart-fill` |
| Base Finder Protection | on (inside freecam) | `freecam.base-finder-protection` |
| Terrain Protection | on (inside freecam) | `freecam.terrain-protection` |
| F3 pie chart protection | on (inside freecam) | `freecam.pie-chart-protection` |

Nothing else from FPAntiFreecam was ported.

## 2. Config

```yaml
culling:
  hanging-entities: true        # restart needed
  blocks:
    signs: true                 # restart needed
  freecam:
    enabled: false
    worlds: [world]             # world names
    protection-y: 60            # protection on at feet Y >= this
    deep-deactivation-y: 0      # always off below this
    ceiling-y: 52               # hidden range = world min .. ceiling-y (also the end of terrain protection)
    void-y: -64
    raycast-activation: true    # between the two Ys: on while looking up or with an open path up
    reveal-radius: 6            # blocks around the player that stay real
    reveal-max-distance: 24     # Base Finder reveal: max distance of a revealed cell (per axis)
    reveal-max-cells: 2500      # budget of revealed cells per pass
    reveal-hide-delay-cycles: 3 # masked again only after this many passes out of sight (1 = immediately)
    reveal-third-person: true   # check the two F5 cameras too
    reveal-skip-when-still: true
    reveal-grace-ticks: 40      # (reserved, currently unused)
    smart-fill: true
    sample-radius-sections: 1   # (reserved, currently unused)
    max-palette-size: 6         # (reserved, currently unused)
    fallback-block: minecraft:stone
    base-finder-protection: true
    terrain-protection: true    # needs smart-fill, Overworld only
    pie-chart-protection: true
```

## 3. Behaviour

### Signs / paintings / item frames
- `blocks.signs` adds `Tag.ALL_SIGNS` and `Tag.ALL_HANGING_SIGNS` to the block-culling target set (in `PaperBlockCulling` constructor).
- `culling.hanging-entities` makes `PlayerCullingConfig.isCullableEntityType` return true for `minecraft:item_frame`,
  `minecraft:glow_item_frame`, `minecraft:painting`. `DelegatedTrackedEntity.shouldDelegate` fast path now also checks the flag
  (before, an empty `entity-types` skipped everything).

### Anti-FreeCam state
- `ProtectionState`: on at feet Y >= protection-y; off below deep-deactivation-y; in between on only while looking up
  (pitch < -45) or with an open path to the surface (flood fill reaches protection-y). 2 block hysteresis.
- Evaluated by `BaseFinderCuller` on the cull container thread of the player (see section 11). The open path check floods through
  open cells of the occlusion cache (radius 24, 2500 nodes, result reused 2 s / until 4 blocks of movement).
- Hidden range = world min .. `ceiling-y`. Revealed (stays real): sphere of `reveal-radius` around the player plus every open cell the
  occlusion raycaster sees from the player (flood through visible cells, radius `reveal-max-distance`, `reveal-max-cells`, only up to
  ceiling-y+2) plus a 2 block shell. Cells go out of the reveal after `reveal-hide-delay-cycles` passes without being seen.

### Smart Fill (`ChunkMasker`)
- Per 4x4x4 cell the most common fillable rock; all-air cells take the rock of neighbouring cells (up to 8 rounds); leftovers use the
  chunk's most common rock, then `fallback-block`. `smart-fill: false` fills with air.
- Fillable = stone, granite, diorite, andesite, deepslate (axis y only), tuff, dirt, coarse dirt, gravel, sand, red sand, sandstone,
  red sandstone, clay, terracotta, mud, grass block, podzol. Everything else (ores, cobblestone, calcite, rotated deepslate, player blocks)
  is never used as fill (giveaway blocks).
- Columns open to the sky (Y above the first roofing block) are left untouched, so water/surface is not blanketed.

### Base Finder Protection
- Block updates (single and section) inside the hidden range are dropped; mixed section updates get the fill block for hidden entries.
- Light of fully hidden sections is removed (`LightMasker`; light index = section index + 1).
- Block entities in hidden positions are removed from the chunk packet.
- The chunk data is re-encoded through `LevelChunkSection`, so unused palette entries disappear.
- Standalone light packets for hidden sections are masked or dropped.

### Terrain Protection
See section 12. Short version: the cull thread decides from the occlusion cache whether a player below `ceiling-y` is sealed in a cave;
if so everything above his floor (`((feetBlockY >> 4) + 2) * 16`, rising in 16 block steps while he climbs, gone at `ceiling-y`) is a fake
surface in chunk packets, light, heightmaps, block entities, block/section updates, particles, sounds and entity visibility.

### F3 pie chart protection
- Dropped when inside the hidden range (or above the terrain floor): block entity data, block events, level events (effects),
  block destruction, particles, sounds.
- Block entities are removed from chunk packets.
- Non-player entities in the hidden range, and every non-player entity above the fake surface (Terrain Protection), are hidden with
  `Player#hideEntity` and shown again when revealed / when the fake surface is gone (checked every ~2 s or when the floor changes).
  Players are left to the normal player culling.

## 4. Architecture

| Layer | File | Role |
|---|---|---|
| config | `platform-common/.../config/PlayerCullingConfig.java` | `Freecam` section, `Blocks.signs`, `Culling.hangingEntities` |
| platform | `PlatformWorld#isOverworld()`, `PaperWorld` | Overworld flag (cached in the constructor on the main thread) used by the cull thread |
| core (pure Java, tested) | `core/.../core/freecam/` | `BlockClassifier`, `FreecamParams`, `ProtectionState`, `HeightmapCodec`, `LightMasker`, `ChunkMasker`, `RevealField`, **`TerrainSeal`**, **`TerrainTracker`** (new) |
| core | `core/.../culling/BaseFinderCuller.java` | per player pass on the cull thread: activation, **terrain protection (sealed check, floor)**, occlusion reveal, publishes the view, asks for chunk resends |
| core (pure Java, tested) | `core/.../freecam/OcclusionReveal.java`, `RevealDelta.java` | visibility flood, hide-delay hysteresis, chunk diff between views |
| core | `core/.../freecam/FreecamView.java` | immutable per player snapshot, written by the cull thread, read by network threads |
| paper | `platform-paper/.../freecam/FreecamManager.java` | main thread half: joins/teleports (bootstrap view), chunk resend queue, entity hiding (hidden range and above the fake surface). No block access anymore |
| paper | `.../freecam/FreecamAccess.java` | what the network layer needs: reads the view from the `CullPlayer` |
| paper | `.../util/PaperNmsAdapter.java` | `enableFreecam`, `disableFreecam`, `resendChunk` (default no-op) |
| paper | `.../PlayerCullingPlugin.java` | starts the manager after `injectNetwork`, shuts it down |
| nms 1.21.11 | `NmsFreecam.java` | packet rewriting, chunk cache, block classifier |
| nms 1.21.11 | `NmsPacketListener.java`, `PaperNmsAdapterImpl.java` | calls `NmsFreecam.rewrite`, drops packets on `null` |

Packet flow: the Netty handler (before `packet_handler`) calls `NmsFreecam.isRelevant(msg)` first (cheap instanceof check), then
`rewrite(player, msg)`. Chunk, light and section packets are copied through their own `STREAM_CODEC` before changes, because Paper may
share packets between players. On any exception the packet is sent unchanged (logged once) - this is NOT fail-closed.

## 5. Performance measures
- Hot path ignores all non-relevant packets before any lookup.
- Rewritten chunk packets are cached (384 entries, LRU) per (world, chunk, active, terrain floor) for chunks without any revealed block;
  a hit needs identical source bytes and light data.
- No per block reveal checks in chunks that no reveal touches.
- Idle players are skipped; open-path flood fill reused for 40 ticks / until 4 blocks of movement.
- Shell expansion only expands the newest layer. Flood fill limited to 2500 nodes.
- Chunk resends only for chunks whose revealed blocks changed; same chunk at most once per 10 ticks; max 240 per tick per player.
- Entity scan every ~2 s.

## 6. Known limitations / not done
- Not compiled. Risky mapped names in `NmsFreecam`: `LevelChunkSection.read/write/setBlockState`, `RegistryAccess.lookupOrThrow`,
  `ServerLevel.getMinY/getSectionsCount`, packet getters, `ClientboundLevelChunkWithLightPacket.STREAM_CODEC`.
- Not fail-closed: a rewrite error sends the real chunk.
- Fake terrain is simplified (flat per chunk).
- Not ported: Anti-Xray, freecam detection, Bedrock handling, Folia, follow-terrain, surface-structure exemptions, line-of-sight sweep.
- Config keys `reveal-grace-ticks`, `sample-radius-sections`, `max-palette-size` are reserved and currently unused.
- (removed: the sealed check no longer reads blocks through Bukkit, it runs on the cull thread, section 12)
- Hanging entity culling costs per entity; big map walls may need `hanging-entities: false`.
- Chunk rewriting runs on the network thread.

## 7. Tests and build
- `core/selftest-basefinder/run.sh` (needs javac + python3) runs `B` (pure reveal logic, differential test against the old flood), `TS` (Terrain Protection logic: `TerrainSeal`, `TerrainTracker` with an injected clock, structure shaped chunk fixtures through `ChunkMasker`), `BO` (real raycaster) and `E` (the real `BaseFinderCuller` end to end with stubbed platform types, including the terrain protection scenarios and a stale-pass test).
- `core/freecam-selftest.java.txt` (class `T`) and `core/freecam-selftest-reveal.java.txt` (class `R`): copy to `.java`, compile together with
  `core/src/main/java/.../core/freecam/*.java`, run `java -cp out T` and `java -cp out R`. Covers heightmap packing, state machine, masking,
  smart fill, reveal, open-sky columns, terrain fake, light masks, flood fill, shell.
- `.github/workflows/build.yml`: runs `core/selftest-basefinder/run.sh` and then builds `:plugin-paper:shadowJar` (artifact `PlayerCulling-Paper`).
  (An older revision of this file mentioned a separate `build-anti-freecam.yml`; it is not part of this repository.) A compile failure in the
  Gradle step is the first real compile of the Paper side, `NmsFreecam` is the most likely place.

## 8. Troubleshooting
- Real caves/chests visible: `freecam.enabled`, world name in `worlds`, player feet Y >= `protection-y`, look for "Anti-FreeCam enabled" in the log.
- "not available on this server version": not Paper 1.21.11 protocol 774, or NMS init failed (see error above it).
- Log "Anti-FreeCam failed to rewrite a packet": a mapping or layout mismatch; the chunk was sent unrevealed-real. Send the stack trace.
- Stone shows up near the player: raise `reveal-radius`, check `ceiling-y` is not above the real cave area.
- Chunks show a fake surface for a moment after joining/teleporting underground: expected, the bootstrap assumes sealed until the cull thread has decided (section 12.2). If it never goes away, the probe stays `UNKNOWN` (neighbour chunks without occlusion data) or the cave really is sealed.
- Fake surface never disappears for a player in an open cave: check `/playerculling toggle` (culling on), `scheduler.max-threads`, and that the player is below `ceiling-y` (terrain protection ends at `ceiling-y`).
- `/playerculling structures` lists nothing: no loaded chunk with a structure within 3 chunks, or the Paper API call failed (check the log).
- High CPU on join waves: check the cache is hit (same chunks for many players), lower view distance, or disable `terrain-protection`.

## 8b. Optimization pass 1 (implemented, behaviour identical)

Rule for this pass: output must stay byte for byte the same as before. Everything in `core/` and `FreecamView` is checked
against the ORIGINAL implementations (kept inside the test files as `*Ref` classes) with random input; the NMS and manager
changes are mechanical and were reviewed line by line, but are **not compiled against Paper** (same status as the rest).

| Change | Where | Effect |
|---|---|---|
| `PackedSet` (primitive long set) replaces `HashSet<Long>` for flood results, shell and reveal | `core/.../PackedSet.java`, `RevealField` | no boxing/node garbage per flood, `contains(long)` allocates nothing; about 3x faster flood + shell (2500 nodes, 1.2 ms -> 0.4 ms) |
| Flood queue is an int array, shell uses long arrays | `RevealField` | same BFS order, same budget behaviour, same `passable` call sequence (tested) |
| Smart fill counts in small primitive arrays instead of `HashMap<Integer,Integer>` per cell | `ChunkMasker.buildFill` | same tie rules (most common, lowest id on ties) |
| Column scans (`topSolid`, heightmap compute) walk layer by layer, with last-id memo | `ChunkMasker`, `HeightmapCodec` | sequential memory access instead of 1 KB strides |
| Mask loop: layers above the highest roof skipped, cell table instead of per block index math, no `Reveal` calls when there is none | `ChunkMasker.mask` | ~35% faster per chunk |
| Terrain fake writes constant layers without per block work | `ChunkMasker.fakeTerrain` | ~35% faster per chunk |
| Primitive `isRevealed` / section bit map, cached radius square, `PackedSet` equality with content hash | `FreecamView` | cheaper per block reveal checks on the netty threads, cheaper `sameReveal` |
| Chunk decode remembers the last `BlockState` -> id | `NmsFreecam.chunk` | most of the 98k registry lookups per chunk disappear |
| Only sections the masking can touch are backed up and re-encoded; unchanged sections skipped with `Arrays.equals`; `byId` memo | `NmsFreecam.chunk` | no 16 KB clone and no 4096 loop for the sections above the ceiling |
| Non-chunk packets return immediately for players with nothing hidden | `NmsFreecam.rewrite` | sounds/particles/block events of unprotected players cost one lookup |
| Section block updates no longer allocate a `BlockPos` per entry | `NmsFreecam.sectionUpdate` | less garbage during mass block changes |
| Per evaluation chunk-loaded memo + cached world limits in the flood probe | `FreecamManager.Probe` (historical, removed in section 12) | most `isChunkLoaded` map lookups gone from the main thread |
| Resend diff over primitives, chunks queued once; deferred set only when needed; tick read once | `FreecamManager` | less garbage per player move |
| Entity scan skipped while nothing is hidden and nothing needs showing; one reusable `Location` | `FreecamManager.updateEntities` | removes the `getNearbyEntities` scan for inactive players |

What was NOT changed on purpose (it would change behaviour): which sections the smart fill samples (it still uses the whole chunk
column, including above the ceiling), the `HashMap` in the terrain surface block vote (ties depend on its iteration order),
fail-open error handling, all config keys and defaults.

Test files (all run in CI): `freecam-selftest.java.txt` (T), `freecam-selftest-reveal.java.txt` (R),
`freecam-selftest-optim.java.txt` (O, ~790k randomized comparisons against the original code, `java -cp out O bench` prints timings),
`freecam-selftest-view.java.txt` (V, FreecamView vs original, needs `FreecamView.java` on the javac line).

## 9. Optimization WIP (planned, NOT implemented)

Ordered by expected gain for a 50 player server. Measure with spark first; do the top ones only if they show up.

Status after pass 1: #6 done, #3 partly (state memo, no palette fast path yet), #4 partly (chunk-loaded memo, still Bukkit `isPassable` for the terrain check only), #9 partly (primitive section map, reveal itself is still a set). The rest is still open.
Status after the occlusion rework (sections 11 and 12): #5 done (reveal, activation and the terrain protection sealed check run on the cull threads, no Bukkit access), #4 done for all floods (they read the occlusion cache).

| # | Idea | Why / expected gain | Risk / notes |
|---|---|---|---|
| 1 | Do the chunk rewrite off the Netty IO thread (dedicated small executor, hand the packet back with `ctx.executor()`) | Netty threads also serve network IO; a join wave can delay all connections | Packet order per player must be kept (queue per player); more code |
| 2 | Rewrite only the sections that need it: decode just sections up to `ceiling-y` and copy the bytes of the sections above untouched | Sections above ceiling are ~60% of a chunk, they are decoded and re-encoded for nothing now | Needs the wire length of each section (read once, slice bytes); do after the code compiles |
| 3 | Skip sections that are a single value (all stone / all air) with a fast path using the palette instead of 4096 `getBlockState` calls | Large part of the decode cost | `LevelChunkSection` palette access, version specific |
| 4 | Replace Bukkit `Block#isPassable` in the flood fills with direct NMS chunk section reads (`ChunkAccess`/`PaperNmsChunkAccess`, which the plugin already has) | Avoids `CraftBlock` allocation and chunk lookups per node, main thread relief | Must stay main-thread safe; reuse the existing occlusion cache |
| 5 | Run the reveal flood fill async on a chunk snapshot instead of the main thread | Removes the last per player main thread cost | Needs snapshots (copy cost) or the cull scheduler's chunk cache |
| 6 | Replace `HashSet<Long>` / `ArrayDeque<int[]>` in `RevealField` by a fastutil `LongOpenHashSet` and a primitive int queue | Less garbage per flood fill (many per second on 50 players) | fastutil is available in platform-common (compileOnlyApi) |
| 7 | Precompute the per chunk fill (cell map) once per chunk version and share it between players | Smart Fill cell map is rebuilt for every player's copy of a chunk if the cache misses (reveal chunks) | Cache invalidation by the source-bytes check already exists |
| 8 | Cache hit for chunks WITH reveal: reuse the packet when two players share the same revealed set in that chunk | Players standing in the same cave | Rare, low priority |
| 9 | Make `FreecamView` reveal a bitset per chunk section instead of a `Set<Long>` | Faster `isRevealed`, smaller memory, cheaper set difference for resends | Only worth it if profiling shows `isRevealed` hot |
| 10 | Batch chunk resends into one tick budget shared by all players (not 240 per player) | Avoids a tick spike when many players change state together | Needs a global queue and fairness |
| 11 | Entity hiding: use the Paper entity tracker / existing entity culling path instead of `getNearbyEntities` + `hideEntity` | One mechanism, no extra scan | Needs a Paper NMS hook, depends on `DelegatedTrackedEntity` |
| 12 | Distance limit for hanging entity culling (item frames / paintings): only cull when the viewer is closer than N and the frame is not in a map wall cluster | Map walls make thousands of tracked frames | Config `hanging-entities-max-distance` |
| 13 | Adaptive throttling: when the server MSPT is high, run the manager tick every 20 ticks instead of 10 and lower the node limits | Keeps the plugin from adding load when the server is already struggling | Needs an MSPT reading (`Bukkit.getAverageTickTime`) |
| 14 | Metrics: counters for rewritten chunks, cache hits/misses, rewrite nanoseconds, dropped packets, resends; expose in `/playerculling` | Needed to decide which of the above matter | Small, do this first |

## 10. Correctness WIP (planned, NOT implemented)
- Fail-closed mode: on a rewrite error drop the chunk and re-request it instead of sending the real one (ChunkVeil does this).
- Implement or remove the unused config keys (`reveal-grace-ticks`, `sample-radius-sections`, `max-palette-size`).
- Use `void-y` (hard stone floor at the bottom of the world); it is read but not applied separately yet.
- Align `ceiling-y` to a multiple of 16 or mask the partial section's light (light in the section crossing the cutoff is only masked when the whole section is hidden).
- Terrain protection above a seal in the Nether/End is intentionally off (Overworld only, `PlatformWorld#isOverworld`); decide if End needs a variant.
- Replace the flat fake terrain by a per chunk height that follows the real land shape more closely (smoothing between neighbour chunks).
- Reload support (`/playerculling reload` should restart the freecam manager with new settings; now a restart is needed).
- Automated packet round trip test inside a Paper test server (CI job booting Paper 1.21.11 with a fake client) to catch the mapped name risks without a manual test.

## 11. Base Finder on the occlusion system (reveal + activation moved to the cull threads)

What changed: the per player reveal (`FreecamManager#evaluate`: connected-air flood with `Block#isPassable` on the main thread every
10 ticks) was replaced by `BaseFinderCuller`, which runs inside `CullPlayer#cull()` on the `CullContainer` threads.

Flow per pass (cull thread):
1. skip if the eye didn't move (0.05 blocks), the view didn't turn (15 degrees, third person only), nothing changed (`world.getBlockCullVersion()`,
   at most every 500 ms for version-only changes);
2. on/off state (`ProtectionState`), open path flood through the occlusion cache (cells of chunks without data count as closed; if the answer is
   unknown the earlier answer is kept, or "protect" when there is none);
3. `OcclusionReveal.visibleCells`: BFS from the player cell, a neighbour is taken if it is open (not a full opaque cube in all 8 voxels) and
   the faced raycaster (`OcclusionCullingInstance`) sees it from the first person camera or one of the two third person cameras; cells within
   `reveal-radius` are taken without a test; budgets `reveal-max-cells` and 4x that many tests;
4. hysteresis (`RevealDelta#withGrace`), 2 block shell (`RevealField#withShell`), publish the `FreecamView` (volatile), then ask the platform to
   send the changed chunks (`PlatformPlayer#resendBaseFinderChunks` / `resendBaseFinderSurroundings`), drained by `FreecamManager` on the main thread
   (every 2 ticks, max 24 chunks per drain, same chunk at most every 10 ticks).

Fail closed measures:
- `BaseFinderCuller#bootstrap` publishes a masking view (active unless below `deep-deactivation-y`, no reveal beyond the sphere) on join, teleport,
  respawn and world change, before the chunks are sent. For teleports the cull thread ignores the old live position until the player arrived
  (max 5 s). An epoch counter discards a pass that was running while a bootstrap/release happened.
- chunk data not computed: not revealed; the pass is skipped while the player's own chunk isn't computed.
- `/playerculling toggle` off: `CullContainer#toggleCulling` releases the views (the threads park, a view would go stale) and the real chunks are sent again.
- A pass that throws is logged (max every 10 s) and keeps the last view.

Behaviour differences to the old flood fill (all intended, see the tests):
- only what has a line of sight is real, not all connected air. Cells that go out of sight are masked again after `reveal-hide-delay-cycles` passes.
- the "open path to the surface" check treats any non fully opaque cell as open (glass, leaves, water are open; the old one used `Block#isPassable`).
- the pass is part of the container's time budget (`scheduler.max-cull-time`); a pass costs about 1.2 ms in a worst case cavern (2500 cells, 3 cameras, measured
  by `BO`), the old flood about 0.5 ms but on the main thread.

Raycaster quirk found while testing: `OcclusionCullingInstance` never targets the max side faces (+x/+y/+z) of a box that is exactly a whole number of
voxels wide, so a one block cell is not seen from cells west/north/below the eye. `BaseFinderCuller` therefore checks a cell box shrunk by 0.1 voxel.
The block culling (`CullPlayer#isCellVisible`) still uses exact 2x2x2 boxes and has this quirk too (not changed: it would change the culling results).

Still NOT done / not compiled: the Paper side (`FreecamManager`, `PaperPlayer`, `NmsFreecam` import) was not compiled against Paper; `BaseFinderCuller`
compiles and runs in the `E` harness against stubbed platform types only. Reveal changes still resend whole chunks; sending only the changed blocks
(multi block change + light update for newly touched sections) would cut the pop-in latency and the client re-meshing, it is the next step.
Entity hiding (F3 counter) still runs on the main thread (needs `getNearbyEntities` / `hideEntity`).

## 12. Terrain Protection on the occlusion system (current design)

Replaces the earlier implementation in which `FreecamManager#evaluateTerrain` flooded up to 20000 blocks with `World#getBlockAt(..).isPassable()`
on the main thread (every 0.5 s while a player moved, plus on join/teleport). That code and its `Probe` helper were removed.

### 12.1 Components

| Class | Thread | Responsibility |
|---|---|---|
| `TerrainSeal` (core/freecam, pure) | cull thread | `probe(...)`: flood (radius 48, 20000 nodes) from the player cell through open cells, target `ceilingY + 1`. Returns `SEALED`, `OPEN` or `UNKNOWN`. `stepFloor(y)` = `((y >> 4) + 2) << 4`. |
| `TerrainTracker` (core/freecam, pure) | cull thread only | state machine: `begin` (fail closed), `probeDue`/`record` (timing, provisional answers), `step` (rising floor, end at `ceiling-y`), `clear`. Takes the time as an argument, no clock of its own. |
| `BaseFinderCuller` | cull thread (`CullContainer`) | owns one `TerrainTracker` per player, runs the probe through `PassSight#isOpen` (the voxel cache of `ChunkOcclusionDataProvider`, same rule as the reveal: a cell is open if one of its 2x2x2 voxels is not an opaque full cube), publishes the floor inside the immutable `FreecamView`. `bootstrap(...)` publishes the fail-closed floor. |
| `PlatformWorld#isOverworld()` / `PaperWorld` | any | Overworld-only switch, read from a final field. |
| `PlayerCullingStructuresCommand`, `StructureExposure`, `PlatformStructure`, `PlatformWorld#getStructures` | main thread (command) | `/playerculling structures`: real structure Y ranges vs `ceiling-y`, see 12.5b. Diagnostic only, does not affect protection. |
| `FreecamView.terrainFloorY` | published volatile | what the network threads read. `RevealDelta.needsFullResend` triggers a full resend when it changes. |
| `FreecamManager` | main thread | bootstrap on join/teleport/respawn/world change, resend queue drain, entity hiding. No block access. |
| `ChunkMasker#fakeTerrain`, `HeightmapCodec`, `LightMasker`, `NmsFreecam` | netty threads / pure | build the fake surface in the chunk packet (unchanged algorithm: one flat height per chunk, smart-fill rock below, most common surface block on top). |

### 12.2 Flow

1. Join / teleport / respawn / world change (main thread): `BaseFinderCuller#bootstrap`. If terrain protection is on (`terrain-protection`,
   `smart-fill`, Overworld) and the player's Y is below `ceiling-y`, the published view already has `terrainFloorY = stepFloor(y)`: the first chunks
   are fake (fail closed). The old code decided synchronously before the chunks were sent; the new code decides a few milliseconds later on the cull
   thread and, if the player turns out not to be sealed, sends the chunks again (one extra resend for players who log in underground in the open).
2. Cull pass (cull thread, every cycle of the container): `TerrainTracker#begin` on the first pass after a bootstrap, `step` (rise/end), and, while the
   answer is not final, a probe every 250 ms. A pass is not skipped by `reveal-skip-when-still` while a probe is due.
3. Verdicts: `OPEN` (way to `ceiling-y + 1`, or the cave exceeds the node budget) lifts the floor; `SEALED` keeps it. `UNKNOWN` (a chunk in the probe has no
   occlusion data yet, nothing found) keeps the assumption "sealed". After 5 s of `UNKNOWN` the answer becomes *provisional sealed* and is probed again
   (at most once per second) whenever `PlatformWorld#getBlockCullVersion()` changed, so a neighbour chunk that loads late can still lift it. (The old code
   decided once after 10 tries and never looked again.)
4. A changed floor produces a new `FreecamView`; `BaseFinderCuller#requestResends` asks for all chunks around the player
   (`PlatformPlayer#resendBaseFinderSurroundings`), drained on the main thread (24 chunks / 2 ticks, each chunk at most every 10 ticks).

### 12.3 Thread safety and stale results

- All tracker state is touched by the player's cull thread only. The only writers from other threads are `bootstrap` and `release` (main thread), under
  `publishLock`, bumping an `epoch`.
- A pass remembers the epoch it started with and discards its result at publish time if the epoch changed (teleport/respawn/join/release during the pass).
  Verified by test `E`: a teleport injected into the middle of a pass makes the pass result disappear; with the epoch check removed this test fails.
- On an epoch change the tracker and all pass state are cleared; the same happens if the player's world id changed without a bootstrap.
- Teleports: while `hold` is set the pass ignores the live position until the player is within 2 blocks of the target (max 5 s), so the old place can't
  produce a floor for the new place.
- Missing data is never read as "solid": the probe reports `UNKNOWN`, chunks are only ever *created* in the cache object sense (same as the existing path
  check), unloaded chunks are removed from the cache by `PlayerCullingListener#onChunkUnload`.
- Cost: a probe is one flood of at most 20000 nodes inside the container's `max-cull-time` budget, only until the answer is final (usually the first pass).

### 12.4 Packet path (`NmsFreecam`), changes in this rework
- Block updates, section updates and standalone light packets now apply the fake terrain even when `base-finder-protection` is off (before they were
  skipped entirely) and even when the hidden range is not active (before `lightUpdate` returned early for `active == false`, so a sealed player with the
  protection off still received real light above the fake surface).
- Light of the section that contains `floor + 1` is dropped as well (it has 15 fake rows, its light described the real cave layout). The floor is a
  multiple of 16, so this costs the light of exactly one real row.
- Chunk packets: block entities above the floor are removed whenever terrain protection is on.
- Cache: rewritten chunk packets are keyed by (world, chunk, active, floor) and only used when the source bytes and light data are identical, so a changed
  terrain or a changed floor never serves a stale packet. UNTESTED against a real server.

### 12.5 Structure coverage: what the code does, not what a config list says
There is no structure registry. Protection works on block data, so a feature is protected if all of these hold (checked for synthetic layouts in test `TS`):

| Situation | Result |
|---|---|
| Feature inside `[world min .. ceiling-y]`, below the roof of its column, not in the reveal | every non-rock block is replaced by smart-fill rock, cavities become rock, block entities and light of fully masked sections are removed. Covers deep hollow structures (ancient city, trial chamber, stronghold, mineshaft, dungeon) and features inside rock (fossils, amethyst geodes, buried chambers), *if their Y range is below `ceiling-y`*. |
| Underground feature above `ceiling-y` (a dungeon, mineshaft, igloo basement or desert pyramid chamber near the surface) | **not hidden** (test `TS` shows it on purpose). Raise `ceiling-y` to cover it; the price is that bases in that range are masked too. |
| Above the surface (villages, outposts, ocean monument, shipwrecks, ocean ruins, jungle temples, swamp huts, ruined portals, trail ruins on the surface) | **not hidden by the hidden range** (columns are open to the sky above their roof, `ChunkMasker#mask`). Water is not a roof, so structures standing on the sea floor count as open. They are only replaced by the fake surface while a player is sealed in a cave (everything above his floor). |
| Sealed player, any structure/entity above his floor | blocks, block entities, light, heightmaps, block updates, particles, sounds and non-player entities above the floor are fake/hidden. |
| Nether (fortress, bastion, ruined portal) and End (city, ship, gateway) | the hidden range is the same Y band as in the Overworld (`worlds`), terrain protection is Overworld only. These structures are **not** meaningfully protected. |

I did not verify actual structure Y ranges of the Minecraft version against worldgen data here; whether a given structure type lies below `ceiling-y`
on your world has to be checked on the server (for example with `Chunk#getStructures()` bounding boxes) before relying on it.

### 12.5b Third-party structure height estimates vs the code (NOT verified, NOT used by the code)
The table below was collected from a third-party structure site (structures.astroworldmc.com) and a wiki summary. The values are estimates, not worldgen
bounding boxes, and nothing in the code reads them: there is no per-structure data anywhere. The only link between a structure and the protection is the
single number `ceiling-y` (default 52). "Below 52" is therefore a reading of an estimate, not a test result. Some rows look suspicious (for example Trail
Ruins "-15 to 2" may be a depth, and mineshafts are believed to reach higher in badlands): check on a real chunk before trusting a row.

| Structure | Estimated Y | Below `ceiling-y` 52? |
|---|---|---|
| Ancient City | -64 to -30 | likely yes |
| Trial Chambers | starting room -40 to -20, most rooms -20 to 0 (full bounds not established) | likely yes |
| Stronghold | -30 to 0 | likely yes |
| Amethyst Geode (a feature, not a structure) | -58 to 30 | likely yes |
| Trail Ruins | -15 to 2 (doubtful) | unclear |
| Mineshaft | -60 to 50 | not guaranteed |
| Ocean Monument | 30 to 60 | straddles: the part under its own roof below 52 is masked, the rest stays real |
| Ocean Ruins, Shipwreck | 30 to 65 | straddles / no |
| Buried Treasure | 60 to 65 | no |
| Ruined Portal (Overworld) | -60 to 100 | no (partly) |
| Desert Pyramid, Jungle Pyramid, Igloo, Swamp Hut, Village, Pillager Outpost, Woodland Mansion | 60 to 90 | no (surface) |
| Nether Fortress, Bastion Remnant, Ruined Portal (Nether), Nether Fossils | 30 to 100 / variable | no, Nether is not handled |
| End City, End Ship | 50 to 100 | no, End is not handled |
| Dungeons, fossils | not in the table | not established, no structure data for features |

To get real numbers instead of estimates use `/playerculling structures` (permission `playerculling.command.structures`, player only). It lists the
structures in the loaded chunks within 3 chunks of you with their bounding box Y range from the server's own worldgen data
(`PlatformWorld#getStructures`, `PaperWorld` via Paper `Chunk#getStructures()`, never loads a chunk) and marks each one against `ceiling-y` with
`StructureExposure.classify`: green INSIDE, yellow STRADDLES, red ABOVE. Classes: `PlayerCullingStructuresCommand` (core), `StructureExposure` (pure,
tested in `TS`), `PlatformStructure` (record). The Paper API calls are not compiled yet. Dungeons, fossils and geodes are features, not structures, so
they are not listed and still need a separate scan of real chunks. The bounding box is the whole structure, so a structure can be flagged STRADDLES
even if only a thin part (a tower tip) is above `ceiling-y`. A higher `ceiling-y` (for example 62) covers more shallow features and also masks
player bases under roofs up to that height. Surface structures are left visible by design (judgment, not tested).

### 12.6 Known gaps (not fixed in this rework)
- Biome data: the chunk packet carries biomes per section; `NmsFreecam` rewrites block states only, so biome cells of masked/faked sections (deep dark,
  lush caves, dripstone) still reach the client. A client that reads biomes can infer caves and, indirectly, structures.
- `ClientboundChunksBiomesPacket` is not touched either.
- Light of a section that crosses `ceiling-y` is only masked when the whole section is hidden.
- The fake terrain is flat per chunk (visible as a plateau in a freecam client, not as terrain that follows the real land).
- Entity hiding runs on the main thread every ~2 s, so a freshly spawned entity above the fake surface can be visible for up to that long.
- A sealed player's probe radius is 48; a player deep below `ceiling-y - 48` can never reach the target and counts as sealed unless the cave is big
  enough to exhaust the node budget (same as the old behaviour).
- Everything in `NmsFreecam`, `FreecamManager`, `PaperWorld` was not compiled and not run on a server. Verify the client-visible chunk, light and entity
  packets with a packet logging client on a staging server before claiming protection for any structure.

## 13. Change list of the Terrain Protection rework

New:
- `core/.../freecam/TerrainSeal.java`, `TerrainTracker.java`, `StructureExposure.java`
- `core/.../commands/builtin/PlayerCullingStructuresCommand.java`
- `platform-common/.../platform/world/PlatformStructure.java`
- `core/selftest-basefinder/TS.java.txt` (new test), terrain section and stale-pass test in `E.java.txt`
- `PlatformWorld#isOverworld()`, `PlatformWorld#getStructures(...)`, overridden in `PaperWorld`
- CI step "Anti-FreeCam logic tests" in `.github/workflows/build.yml`

Modified:
- `BaseFinderCuller`: owns a `TerrainTracker`, runs the sealed probe, `bootstrap(world, x, y, z, waitForTarget)` lost its `terrainFloor` parameter, world change reset
- `FreecamManager`: no block access, entity hiding also above the fake surface
- `NmsFreecam`: terrain applies independently of `base-finder-protection` and `active`, light of the floor section, block entities above the floor
- `PlayerCullingCommand`: registers `structures`
- docs: config defaults corrected (`protection-y` 60, `ceiling-y` 52), sections 3, 4, 6, 7, 9, 11, 12, 13, `FREECAM.md`, `KNOWLEDGE_BASE.md`, README command table

Removed:
- `FreecamManager#evaluateTerrain`, `Probe`, `stepFloor`, `evaluate`, the state fields for the old check
- `BaseFinderCuller#setTerrainFloor` / `getTerrainFloor`
- the claim of a separate `build-anti-freecam.yml` workflow (not in this repository)

Status: pure logic and `BaseFinderCuller` verified with javac tests (`core/selftest-basefinder/run.sh`). `NmsFreecam`, `FreecamManager`, `PaperWorld`, the structures command and everything else Paper-side is not compiled and not run on a server.
