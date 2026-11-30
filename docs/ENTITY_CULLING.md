# Entity culling (villagers and other mobs) - Knowledge Base

PlayerCulling normally hides **players** that are behind walls. This change lets it hide
**configured non-player entities** (villagers, iron golems, ...) the same way, so ESP / wallhack
clients can't see them through blocks.

## Quick start

`plugins/PlayerCulling/config.yml`:

```yaml
culling:
  entity-types:
    - minecraft:villager
    - minecraft:wandering_trader
    - minecraft:iron_golem
```

Restart the server afterwards. Default is `[]` (feature off).

## Support matrix

| Platform                         | Entity culling |
|----------------------------------|----------------|
| Paper 1.21.11 (`nms-12111`)      | Yes            |
| Other Paper / Folia / Fabric     | No (option is ignored, behaves as before) |

## Behavior

- A listed mob is hidden from a player when it is occluded by blocks (first person, third person back, third person front),
  or the player has blindness / darkness and the mob is far away.
- Glowing mobs are never hidden.
- Mobs outside the player's tracking range are not sent by the server anyway and are not tracked as "hidden".
- Name tags are not specially handled for mobs.
- `playerculling.bypass` permission, spectator mode and blacklisted worlds also disable mob culling for that player.

## Commands / API

- `/playerculling hidden` lists hidden players and shows a count of hidden non-player entities.
- `/playerculling performance` still counts hidden **players** only.
- `PlayerCullingApi#getHiddenPlayers` returns players only (mob UUIDs are excluded).

## How it works (for developers)

| Part | File | What changed |
|------|------|--------------|
| Config | `PlayerCullingConfig.Culling` | `entityTypes` + `isCullableEntityType(String)` |
| World registry | `PlatformWorld` | thread-safe registry of cullable entities (`add/remove/clear/getCullableEntities`) |
| Culling loop | `CullPlayer` | iterates registry entities after players; hidden mobs tracked in `hiddenEntities` with a cycle stamp so dead/unloaded mobs are pruned |
| Tracker hook | `platform-paper-nms-12111/DelegatedTrackedEntity` | `CustomEntityMap` also delegates configured entity types; delegate `updatePlayer` removes the pairing when the viewer has the mob hidden; inserts are queued (map instead of a single slot) |
| Show again | `PaperNmsAdapterImpl#addEntityPairing` | when a mob becomes visible, calls `TrackedEntity#updatePlayer` on the main thread (respects tracking range) |
| Platform API | `PlatformEntity#isGlowing`, `PlatformPlayer#addDirectEntityPairing`, `PaperNmsAdapter#addEntityPairing` | default methods, so other modules compile unchanged |
| Lookup | `CullShip#getPlayer` | lock-free (`ConcurrentHashMap`) because trackers call it per mob |

Flow: tracker puts a configured mob -> queued -> on next `values()` call a delegate tracker replaces it and the mob
is registered in the world registry -> async cull threads test occlusion per viewer and update the viewer's `hidden`
set -> the delegate tracker consults that set every update.

## Performance notes

- Cost is roughly `viewers x listed mobs in the world` per cull cycle.
- Villagers/golems/traders: fine. Zombies, cows, chickens on busy worlds: noticeable load.
- Watch `/playerculling performance` after adding types.

## Troubleshooting

| Symptom | Likely cause / fix |
|---------|--------------------|
| Mobs not hidden | Server not Paper 1.21.11, or `entity-types` empty/typo (needs `minecraft:` registry name), or server not restarted |
| Mob invisible for a moment when you round a corner | Normal: it is shown on the next cull cycle |
| Build fails on `git describe` | Fixed: build falls back to `untagged` when the repo has no tags |
| Workflow can't find jar | Artifact path is `build/libs/PlayerCulling-*-paper.jar`; check the build step log |
| `Failed to inject into entity tracker` in log | Mob is kept tracked without culling; report with the stack trace |

## Build

GitHub Actions: `.github/workflows/build.yml` (push or "Run workflow") -> artifact `PlayerCulling-Paper`.
Local: `./gradlew :plugin-paper:shadowJar` (JDK 21) -> `build/libs/PlayerCulling-*-paper.jar`.

## Known limitations

- Not compiled/tested by the author of this change; test on a staging server first.
- Changing `entity-types` needs a restart for already-loaded mobs.
- Only Paper 1.21.11 is implemented; ports to other NMS modules would need the same `DelegatedTrackedEntity` changes.
