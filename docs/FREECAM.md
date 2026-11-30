# Anti-FreeCam (Paper 1.21.11 only, default off)

Hides everything below a set Y while a player is on the surface, so a freecam / chunk finder client has nothing
real to look at underground.

```yaml
culling:
  hanging-entities: true        # item frames, glow item frames, paintings are culled like entities
  blocks:
    signs: true                 # all (hanging) signs are culled like the other block types
  freecam:
    enabled: false
    worlds: [world]             # world names
    protection-y: 60            # on at feet Y >= this
    deep-deactivation-y: 0      # always off below this
    ceiling-y: 52               # hidden / camouflaged range is [world min .. ceiling-y]
    void-y: -64
    raycast-activation: true    # between the two: on while looking up or with an open path to the surface
    reveal-radius: 6            # blocks around the player which are always real
    reveal-max-distance: 24     # revealed cells are at most this far away (per axis)
    reveal-max-cells: 2500      # budget of revealed cells per pass
    reveal-hide-delay-cycles: 3 # a cell is masked again after this many passes out of sight (1 = at once)
    reveal-third-person: true   # also check the two F5 cameras
    reveal-skip-when-still: true
    smart-fill: true            # rock copied from the surrounding terrain instead of air
    sample-radius-sections: 1
    max-palette-size: 6
    fallback-block: minecraft:stone
    base-finder-protection: true
    terrain-protection: true    # needs smart-fill, Overworld only
    pie-chart-protection: true
```

## Features

- **Anti-FreeCam**: chunk packets sent to a protected player get their hidden range replaced. Blocks next to the
  player and every open cell he can see (plus a 2 block shell) stay real. What he can see is computed on the
  PlayerCulling cull threads with the occlusion raycaster (see "Base Finder on the occlusion system" below). State changes use a 2 block
  hysteresis. When the area around a player changes, the affected chunks are sent again.
- **Smart Fill**: per 4x4x4 cell the most common natural rock (stone, deepslate, dirt, sand, ...) of the chunk is
  used; all-air cells (caves) take the rock of the cells around them. Columns open to the sky are left alone.
- **Base Finder Protection**: block updates inside the hidden range are dropped, the light of fully hidden
  sections is removed, block entities are removed from the chunk packet, and the packet is re-encoded so unused palette
  entries disappear. Giveaway blocks (rotated deepslate, calcite, cobblestone, ores, player blocks) are never used as fill.
- **Terrain Protection**: if a player joins / teleports / respawns below `ceiling-y` and the cull thread finds him sealed in a cave (a flood of
  up to 20000 cells through the occlusion cache neither reaches `ceiling-y + 1` nor runs out of budget), everything above his floor is replaced by a
  fake surface: one flat height per chunk (average of the real surface), stone below, the most common real surface block on top; light, heightmaps,
  block entities, updates, particles, sounds and non-player entities above the floor are faked or hidden too. Until the check has an answer the player
  is assumed sealed (fail closed). The floor rises in 16 block steps while he climbs and disappears at `ceiling-y`. Overworld only.
- **Pie chart protection**: block entity data, block events, level events (effects), block destruction, particles and sounds
  inside the hidden range are dropped, block entities are removed from chunk packets, and non-player entities in the
  hidden range are hidden with `Player#hideEntity`.

## Base Finder on the occlusion system
The reveal and the on/off decision are no longer computed on the main thread with a connected-air flood fill. They
run inside `CullPlayer#cull()` (`BaseFinderCuller`), on the same `CullContainer` threads, with the same time budget,
voxel cache and faced raycaster as player and block culling:
- a flood starts in the player's cell and only expands into open cells the raycaster can see from the first person
  camera or one of the two third person cameras. A tunnel behind a corner, or a cave only connected through a
  detour, is not revealed (the old flood revealed all connected air within 24 blocks / 2500 cells);
- chunks whose occlusion data isn't computed yet are treated as closed (fail closed);
- the result is an immutable `FreecamView` published through a volatile field; the netty threads read it;
- when the reveal changed, the cull thread asks for the affected chunks, the main thread sends them again (rate limited).

## Terrain Protection on the occlusion system
The sealed check (`TerrainSeal`) and the floor state (`TerrainTracker`) run inside `BaseFinderCuller` on the `CullContainer` threads, on the same voxel
cache as the reveal. The main thread no longer reads blocks for this. Stale results are dropped with an epoch counter, teleports hold the pass until the
player arrived. Details, structure coverage and gaps: `ANTIFREECAM_KNOWLEDGE_BASE.md` section 12.

## Checking structure heights
`/playerculling structures` (permission `playerculling.command.structures`) lists the generated structures within 3 loaded chunks of you with their real
Y range and marks them against `ceiling-y`: green inside the hidden range, yellow partly above, red above. Dungeons, fossils and geodes are not
structures and are not listed. Details and a third-party estimate table: `ANTIFREECAM_KNOWLEDGE_BASE.md` 12.5b.

## Not ported from FPAntiFreecam
Anti-Xray, freecam detection, Bedrock handling, Folia, follow-terrain, surface-structure exemptions and the line-of-sight sweep.
Terrain protection is a simplified version: the fake surface is flat per chunk.

## Known limitations
- Written without compiling against Paper (see KNOWLEDGE_BASE.md). Only the pure logic has automated tests
  (`core/freecam-selftest*.java.txt` and `core/selftest-basefinder/run.sh`, run with javac). Test on staging.
- Chunk rewriting happens on the network thread; rewritten chunks are cached (384) and shared between players who have no reveal in that chunk.
- On teleport the destination chunk loads asynchronously; until the neighbour chunks have occlusion data the player is treated as sealed (safe). After 5 s the answer becomes provisional and is re-checked whenever world data changes.
- Biome data in chunk packets is not masked (see ANTIFREECAM_KNOWLEDGE_BASE.md section 12.6). Structures above `ceiling-y` or on the surface are not hidden by the hidden range.
- Entities which are hidden in the range are shown again at the next 0.5 s update after the player gets close.
