#!/bin/bash
# Runs the Base Finder checks. Needs a JDK 21 (javac) and python3. Run from anywhere: core/selftest-basefinder/run.sh
#   B  pure logic: OcclusionReveal + RevealDelta (also differential test against the old RevealField flood)
#   BO the reveal on top of the REAL occlusion raycaster (OcclusionCullingInstance), plus a cost measurement
#   TS Terrain Protection logic: TerrainSeal, TerrainTracker (injected clock) and structure shaped fixtures through ChunkMasker
#   E  the real BaseFinderCuller pass end to end (bootstrap, teleport hold, activation, reveal, terrain protection, resends, skip, release)
# Third party libraries (slf4j, adventure, configurate) and the platform interfaces are replaced by tiny stubs.
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$HERE/../.."
JAVAC="${JAVAC:-javac}"
CORE="$ROOT/core/src/main/java/de/pianoman911/playerculling/core"
PC="$ROOT/platform-common/src/main/java/de/pianoman911/playerculling/platformcommon"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
mkdir -p "$W/b/src" "$W/occ/src" "$W/e2e/src" "$W/stub"

echo "== B"
cp "$HERE/B.java.txt" "$W/b/src/B.java"
$JAVAC -d "$W/b" $CORE/freecam/*.java "$W/b/src/B.java" && java -cp "$W/b" B

echo "== TS (TerrainSeal, TerrainTracker, structure fixtures)"
mkdir -p "$W/ts/src"; cp "$HERE/TS.java.txt" "$W/ts/src/TS.java"
$JAVAC -d "$W/ts" $CORE/freecam/*.java "$W/ts/src/TS.java" && java -cp "$W/ts" TS

echo "== BO"
cp "$HERE/BO.java.txt" "$W/occ/src/BO.java"
$JAVAC -d "$W/occ" $(find "$HERE/stubs-occ" -name '*.java') $PC/cache/DataProvider.java $PC/vector/Vec3d.java $PC/vector/Vec3i.java \
  $PC/util/BlockFace.java $PC/util/NumberUtil.java $CORE/occlusion/*.java $CORE/freecam/*.java "$W/occ/src/BO.java"
java -cp "$W/occ" BO

echo "== E (real BaseFinderCuller)"
cp -r "$HERE/stubs-e2e/." "$W/stub/"
python3 - "$PC/config/PlayerCullingConfig.java" "$W/stub" <<'PY'
import sys, os
src = open(sys.argv[1]).read()
i = src.index("public final static class Freecam"); j = src.index("@ConfigSerializable", i)
fr = src[i:j]; fr = fr[:fr.rindex("}") + 1]
d = sys.argv[2] + "/de/pianoman911/playerculling/platformcommon/config"; os.makedirs(d, exist_ok=True)
open(d + "/PlayerCullingConfig.java", "w").write("package de.pianoman911.playerculling.platformcommon.config;\nimport java.util.*;\n"
  "public class PlayerCullingConfig {\n  public Culling culling = new Culling();\n  public static class Culling { public Freecam freecam = new Freecam(); }\n  " + fr + "\n}\n")
PY
cp "$HERE/E.java.txt" "$W/e2e/src/E.java"
$JAVAC -proc:none -d "$W/e2e" -cp "$W/occ" $(find "$W/stub" -name '*.java') $PC/cache/DataProvider.java \
  $CORE/culling/BaseFinderCuller.java $CORE/util/CameraMode.java $CORE/util/ClientsideUtil.java "$W/e2e/src/E.java"
java -cp "$W/e2e:$W/occ" de.pianoman911.playerculling.core.culling.E
