#!/usr/bin/env bash
# Orchestrates the light-engine A/B/C benchmark:
#   vanilla            - stock MC light engine
#   scalablelux-p1     - Starlight algorithm, parallelism=1 (isolates the algorithm)
#   scalablelux-pN     - Starlight algorithm + parallel workers (algorithm + scaling)
# Each config runs a fresh headless flat server that self-halts after writing its CSV rows.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p run
if ! grep -qi '^eula=true' run/eula.txt 2>/dev/null; then
  echo "The Minecraft server runs only once you accept its EULA: read https://aka.ms/MinecraftEULA and, if you agree, put eula=true into run/eula.txt" >&2
  exit 1
fi

JAR="${SLUX_JAR:-/c/Users/zmatek/AppData/Local/Temp/claude/C--Users-zmatek-IdeaProjects/8bd43ebe-14bd-48da-815d-dd08c8218181/scratchpad/mods/ScalableLux-fabric-0.3.0-alpha.0.3.jar}"

RADIUS="${RADIUS:-16}"
ITERS="${ITERS:-3}"
WARMUP="${WARMUP:-1}"
EDITS="${EDITS:-60000}"
PN="${PN:-$(( $(nproc 2>/dev/null || echo 12) / 3 ))}"   # ScalableLux's own default = cores/3

write_cfg () {
  # engine label is auto-detected by the mod (isModLoaded scalablelux) so a mis-loaded
  # jar shows up as 'vanilla' rather than a mislabelled row; parallelism is a separate column.
  cat > run/lightbench.properties <<EOF
lightbench.mode=${MODE:-both}
lightbench.radiusCh=$RADIUS
lightbench.iterations=$ITERS
lightbench.warmup=$WARMUP
lightbench.edits=$EDITS
lightbench.halt=true
lightbench.out=lightbench-results.csv
EOF
}

run_one () {
  local tag="$1" par="$2" usejar="$3"
  rm -rf run/world
  rm -rf run/mods; mkdir -p run/mods run/config
  rm -f run/config/scalablelux.properties
  if [ "$usejar" = "yes" ]; then
    cp "$JAR" run/mods/
    printf 'parallelism=%s\n' "$par" > run/config/scalablelux.properties
  fi
  write_cfg
  echo "======================================================================"
  echo "  RUN: $tag   (parallelism=$par, mods=$usejar)"
  echo "======================================================================"
  ./gradlew runServer --console=plain --no-daemon
}

rm -f run/lightbench-results.csv
echo "cores=$(nproc) | pN=$PN | radius=$RADIUS iters=$ITERS warmup=$WARMUP edits=$EDITS"

run_one "vanilla"            1    no
run_one "scalablelux-p1"     1    yes
run_one "scalablelux-p${PN}" "$PN" yes

echo
echo "================================ RESULTS =============================="
cat run/lightbench-results.csv
