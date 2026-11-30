# PlayerCulling - Knowledge Base

Anti-ESP / anti-wallhack plugin for Paper. It hides what a player can't see (players, optionally mobs, and
configured blocks) so cheat clients have nothing to show through walls.

## 1. What it hides

| Feature | Hides | Default | Docs |
|---------|-------|---------|------|
| Player culling | other players behind blocks | on | README |
| Entity culling | configured mobs (villagers, golems, ...) | off (`entity-types: []`) | ENTITY_CULLING.md |
| Block culling | configured blocks (chests, beds, workstations, signs, ...) | on | BLOCK_CULLING.md |
| Hanging entities | item frames, glow item frames, paintings (`culling.hanging-entities`) | on (Paper 1.21.11) | ENTITY_CULLING.md |
| Anti-FreeCam | everything below a Y level on the surface, Smart Fill, base finder / terrain / F3 pie chart protection | off | FREECAM.md |

## 2. How it works (short)

1. Each online player has a `CullPlayer`. Players are spread over `CullContainer` threads (async).
2. Each cycle the thread raycasts from the player's eye (first person) and, if needed, from the two third person
   camera positions to the target's bounding box. World data comes from a voxel cache (2x2x2 voxels per block).
3. Occluded targets are added to the player's hidden set:
   - players/mobs: the entity tracker stops sending them (Paper 1.21.11 NMS hook),
   - blocks: air is sent for that position to that player only, the real block is sent again when visible.
4. A cycle must finish within `scheduler.max-cull-time` (45 ms). If not, the container "panics" and moves a player
   to another container.

## 3. Block culling details

- Index: `PlatformWorld` keeps packed block positions per chunk (`BlockPosLong`), filled async on `ChunkLoadEvent`
  and kept up to date by place/break/explode/burn/piston/falling-block events.
- Visibility: a block is visible if an open neighbour cell is visible. Fully enclosed blocks are hidden for free.
- Hidden blocks are not sent as air: with `camouflage: true` the client gets the most common plain solid
  neighbour (stone, deepslate, dirt, ...) so no hole is left. Air is only the fallback (`PaperBlockCulling#camouflageFor`).
- Hysteresis: a block is hidden only after it was invisible for `hide-delay-cycles` processed cycles in a row,
  revealing is immediate. This prevents flicker for blocks on the edge of visibility.
- Safety: never hidden within `min-hide-distance` (4) blocks; stale index entries are dropped when they would
  be hidden; chunks re-sent to a client (`PlayerChunkLoadEvent`) are re-hidden on the next cycle.
- Not supported on Folia / Fabric.

Key classes:

| Class | Role |
|-------|------|
| `CullPlayer#cullBlocks` | per-player block visibility pass |
| `PlatformWorld` (cullable blocks) | per-chunk block index |
| `PaperBlockCulling` | index maintenance, hide/reveal packets (main thread), event listeners |
| `PlayerCullingConfig.Blocks` | config section |
| `BlockPosLong` | position packing (same layout as vanilla `BlockPos#asLong`) |

## 4. Configuration

File: `plugins/PlayerCulling/config.yml` (new sections are added automatically on start).

```yaml
scheduler:
  max-threads: 2          # default = CPUs / 3
  max-cull-time: 45       # ms per cycle
culling:
  entity-types:           # e.g. - minecraft:villager (restart needed)
  - minecraft:villager
  hanging-entities: true      # item frames, glow item frames, paintings (restart needed)
  freecam:                    # Anti-FreeCam, off by default, see FREECAM.md
    enabled: false
  blocks:
    signs: true                 # all signs and hanging signs (restart needed)
    enabled: true
    min-hide-distance: 4        # blocks closer than this are never hidden
    max-distance: 128           # not processed beyond this (also capped by view distance)
    camouflage: true            # send surrounding stone/deepslate/dirt instead of air
    chunk-packet-camouflage: false  # also camouflage inside the chunk packet (restart needed), see section 10
    hide-delay-cycles: 3        # hide only after not visible this many cycles in a row (1 = immediately)
    skip-when-still: true       # skip the pass while the eye didn't move and nothing changed
    third-person-distance: 0    # third person cameras only within this distance (0 = always, safest)
    far-distance: 48            # blocks beyond this update only every far-update-interval cycles
    far-update-interval: 3      # 1 = every cycle
    types:                      # ids or #tags (restart needed), tags need the # and quotes
    - minecraft:chest
    - '#minecraft:beds'
    - '#minecraft:shulker_boxes'
    - '#minecraft:anvil'
    - minecraft:hopper
    - minecraft:composter
```

`entity-types` and `blocks.types` need a restart.

## 5. Commands and permissions

| Command / permission | Purpose |
|----------------------|---------|
| `/playerculling hidden` | hidden players, mobs and blocks of yourself |
| `/playerculling performance` | cull times and ray steps |
| `/playerculling structures` (`playerculling.command.structures`) | Anti-FreeCam: structures around you with their real Y range vs `culling.freecam.ceiling-y` (see ANTIFREECAM_KNOWLEDGE_BASE.md 12.5b) |
| `/playerculling reloadconfig` (`playerculling.command.reloadconfig`) | reload config, applies live: all `blocks.*` numbers/flags, `camouflage`. Not applied: `blocks.types`, `entity-types` (restart) |
| `playerculling.bypass` | no culling for that player (default: nobody) |
| spectator mode / blacklisted worlds | no culling |

## 6. Performance

Cost per cycle is roughly `viewers x targets in range x raycasts per target`.

Quick wins:
- lower `blocks.max-distance` (64-96), trim `blocks.types` (furnaces and anvils are numerous),
- keep `entity-types` small (villagers/golems, not farm animals),
- raise `scheduler.max-threads` to 3-4 if average cull time is near `max-cull-time`.

Implemented optimizations (all configurable, see section 4):
1. skip the block pass when the eye didn't move (`skip-when-still`). Third person cameras depend on where the
   player looks, so a turn of more than 1 degree re-checks only the blocks within `third-person-distance`,
2. third person camera checks only for blocks within `third-person-distance`,
3. open-side mask (6 bits) cached per block in `PlatformWorld`, invalidated from `OcclusionChunkCache`
   (block change -> its 6 neighbours, chunk computed -> chunk + 4 neighbours),
4. blocks in chunks beyond `far-distance` update every `far-update-interval` cycles (staggered by chunk),
5. one multi-block packet per chunk (`PaperBlockCulling#apply0`),
6. chunk scan skips all-air sections (`ChunkSnapshot#isSectionEmpty`).

Any block change in the world re-runs the pass for everybody once (the terrain version changes), so the
skip is less effective on servers with constant block updates.

Always compare `/playerculling performance` before and after.

## 7. Troubleshooting

| Symptom | Likely cause / fix |
|---------|--------------------|
| Block flickers / vanishes in F5 | set `third-person-distance: 0`, raise `hide-delay-cycles` (4-5), try `skip-when-still: false`, `far-update-interval: 1` one at a time |
| Beds/shulkers never hidden | tags need `#` and quotes: `'#minecraft:beds'` |
| Villagers still visible | `entity-types` empty or no restart; also never hidden within `min-hide-distance` |
| Chests/beds never hidden | `blocks.enabled: false`, Folia, typo in `types`, or you are within `min-hide-distance` |
| Warning "Unknown block in culling.blocks.types" | wrong id, use `minecraft:chest` or `'#minecraft:beds'` |
| Block pops in when turning a corner | normal, shown on the next cull cycle |
| Block placed by WorldEdit not hidden | picked up on next chunk load |
| "Culling is to slow" in log | raise `max-threads`, lower `max-distance`, trim types |
| Mobs not hidden | not Paper 1.21.11, `entity-types` empty or missing `minecraft:` prefix, no restart |
| Build fails on `git describe` | fixed, falls back to `untagged` |
| Workflow can't find jar | artifact path is `build/libs/PlayerCulling-*-paper.jar` |

## 8. Build

GitHub Actions: `.github/workflows/build.yml` (push or "Run workflow") -> artifact `PlayerCulling-Paper`.
Local: `./gradlew :plugin-paper:shadowJar` (JDK 21) -> `build/libs/PlayerCulling-*-paper.jar`.

## 9. Known limitations

- The real block (and its block entity) is sent with the chunk first and only hidden on the next cycle, a cheat
  client that records block entities on chunk load can still see it once. Fixed by `chunk-packet-camouflage`
  (section 10, off by default).
- The third person cameras use the look direction last known by the server, it can lag behind the client.
- A fake camouflage block is only sent for hidden blocks, never closer than `min-hide-distance`.

- Block culling was written without compiling against Paper; test on staging first.
- Signs (`blocks.signs`), item frames and paintings (`culling.hanging-entities`) are culled; armor stands, particles and sounds are not (Anti-FreeCam drops particles/sounds in its hidden range).
- Entity culling only on Paper 1.21.11 (`nms-12111`).

## 10. Chunk packet camouflage (`culling.blocks.chunk-packet-camouflage`, default `false`)

Closes the "real block is sent with the chunk first" gap (section 9): the configured blocks are replaced by the
surrounding solid block, and their block entities are dropped, inside the chunk packet itself.

How it works (Paper 1.21.11 module only, `platform-paper-nms-12111`):
- `DelegatedChunkPacketBlockController` (already installed per world) forwards `shouldModify`, `getChunkPacketInfo`
  and `modifyBlocks` to `ChunkPacketCamouflage`. While the flag is off nothing is registered and only a volatile
  null check runs per chunk packet.
- A chunk packet is built per player (`PlayerChunkSender#sendChunk`), so its byte buffer is edited in place, the
  chunk and other players' packets are untouched. `shouldModify` knows the player, `modifyBlocks` does not, so the
  player is handed over through a ThreadLocal (both run back to back on the same thread).
- Per section with a target block (`LevelChunkSection#maybeHas` skips all others) the packed block ids in the buffer
  are read and rewritten with Paper's `BitStorageReader/Writer` (same helpers Paper's anti-xray uses). The
  replacement is the most common plain solid neighbour (same rule as `PaperBlockCulling#camouflageFor`), and it must
  already exist in that section's palette: the live palette is never extended. If it doesn't, another suitable
  block from the palette is used, otherwise the real block stays (the normal pass hides it a cycle later).
- Block entity entries of replaced blocks are removed from the packet (found by reflection, fails at startup if the
  layout is unexpected).
- Blocks closer than `min-hide-distance` to the player are left alone. Everything else is hidden, visible or not:
  the plugin treats them as already hidden (`CullPlayer#markBlocksHiddenByPacket`, applied after the
  `PlayerChunkLoadEvent`) and the first cull pass reveals what is visible. Visible chests can therefore show as
  stone for about one cycle after a chunk (re)send.
- The replaced positions are added to the block index right away, so they can always be revealed again.
- Not applied for: players without a `CullPlayer` yet (the very first chunks of a joining player), bypass
  permission, spectators, blacklisted worlds, `blocks.enabled: false`, non-main-thread sends.
- Needs `camouflage: true`. Paper's own anti-xray is not combined with it: if anti-xray wants a chunk, only
  anti-xray runs for it.
- Light data and heightmaps in the packet still describe the real blocks (a chest is not opaque, the replacement
  is), so a lighting difference around a hidden block is possible but harmless.

Status: written against the Paper 1.21.11 sources, the bit rewrite was tested standalone (400 random sections,
4 to 15 bits). It was NOT compiled against the Paper dev bundle. Test on a copy of the world first:
look for chests popping in/out, check `/playerculling hidden`, join/teleport/dimension changes, and compare with a
client that logs block entities on chunk load.


## 11. Anti-FreeCam, signs, paintings, item frames

Full notes: `docs/ANTIFREECAM_KNOWLEDGE_BASE.md` (config, behaviour, architecture, performance, limitations, tests). Anti-FreeCam is off by default and was not compiled against Paper. Its reveal, its on/off decision and Terrain Protection (sealed-cave check, fake surface floor: `TerrainSeal`, `TerrainTracker`) run on the cull container threads with the occlusion raycaster and voxel cache (`BaseFinderCuller`, sections 11 and 12 of that file). The main thread only bootstraps views on join/teleport, drains chunk resends and hides entities. Status: pure logic tested with javac (`core/selftest-basefinder/run.sh`), Paper side not compiled.
