# Block culling (block ESP protection)

PlayerCulling hides **players** (and, optionally, configured mobs) behind walls. Block culling does the same for
**blocks** like chests, beds, crafting tables, so base/storage ESP clients can't see them through walls.

## How it works

1. On every chunk load the plugin indexes the configured block types (async, from a chunk snapshot).
   The index is kept up to date by place/break/explode/burn/piston/falling-block events.
2. Every cull cycle, for each player, every indexed block in range is checked:
   - a block with **no open neighbour cell** (fully enclosed) is hidden immediately,
   - otherwise it is visible if one of its open neighbour cells can be seen from the first person camera
     or one of the two third person cameras (same raycast as for players).
3. Hidden blocks are replaced with **air on that client only** (`Player#sendBlockChange`). When the block becomes
   visible, the real block incl. block entity data (bed colour, ...) is sent again.
4. Chunks the client receives again (`PlayerChunkLoadEvent`) are re-hidden on the next cycle.

Hiding happens per player, the real world is never changed.

## Config (`plugins/PlayerCulling/config.yml`)

```yaml
culling:
  blocks:
    enabled: true
    min-hide-distance: 4   # never hide blocks closer than this (blocks) -> avoids client collision glitches
    max-distance: 128      # not processed beyond this, also capped by the player's view distance
    hide-delay-cycles: 3        # hide only after not visible this many cycles in a row (1 = immediately)
    camouflage: true            # send surrounding stone/deepslate/dirt instead of air for hidden blocks
    skip-when-still: true       # skip the pass while the eye didn't move and nothing changed
    third-person-distance: 0    # third person cameras only for blocks closer than this (0 = always, safest)
    far-distance: 48            # blocks beyond this update only every far-update-interval cycles
    far-update-interval: 3      # 1 = every cycle
    types:                 # block ids, or tags prefixed with #
      - minecraft:chest
      - minecraft:trapped_chest
      - minecraft:ender_chest
      - minecraft:barrel
      - '#minecraft:shulker_boxes'
      - '#minecraft:beds'
      - minecraft:crafting_table
      - minecraft:crafter
      - minecraft:smithing_table
      - minecraft:cartography_table
      - minecraft:fletching_table
      - minecraft:loom
      - minecraft:stonecutter
      - minecraft:grindstone
      - minecraft:enchanting_table
      - minecraft:lectern
      - minecraft:brewing_stand
      - minecraft:furnace
      - minecraft:blast_furnace
      - minecraft:smoker
      - '#minecraft:anvil'
```

Changing `types` needs a server restart. Existing configs get the new section added automatically.

## Commands

`/playerculling hidden` also shows how many blocks are hidden from you.
`playerculling.bypass` (permission), spectator mode and blacklisted worlds disable block culling for that player.

## Support

| Platform | Block culling |
|----------|---------------|
| Paper (all supported versions, uses Bukkit API only) | Yes |
| Folia | No (logs a warning, stays off) |
| Fabric | No (ignored) |

## Known limitations

- Not compiled/tested by the author of this change (no Paper API available offline); test on a staging server first.
- Blocks added by tools that fire no events (WorldEdit, FAWE, command `/setblock`, `/fill`) are picked up on the next
  chunk load. Removed blocks are self-healing (stale entries are dropped the first time they would be hidden).
- Signs are hidden with `blocks.signs`. Item frames and paintings are handled by `culling.hanging-entities` (ENTITY_CULLING.md). Armor stands, particles and sounds are not hidden.
- Cost is roughly `viewers x indexed blocks in range`; enclosed blocks are free, blocks in open view cost a few raycasts.
  Remove types you don't need (e.g. furnaces) on big servers.
- Half of a bed may show for a moment when only the other half is in view.
