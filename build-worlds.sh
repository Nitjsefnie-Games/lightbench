#!/usr/bin/env bash
# Generate a canonical, frozen world per terrain type ONCE, into worlds/<type>/.
# Bench and verify then run off fresh COPIES of these, so terrain is byte-identical by construction:
# no re-population (Minecraft feature spillover is generation-order dependent) and no fluid flow.
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p run
if ! grep -qi '^eula=true' run/eula.txt 2>/dev/null; then
  echo "The Minecraft server runs only once you accept its EULA: read https://aka.ms/MinecraftEULA and, if you agree, put eula=true into run/eula.txt" >&2
  exit 1
fi
RADIUS="${RADIUS:-6}"

build () {
  local type="$1"
  cat > run/server.properties <<EOF
level-type=minecraft\\:$type
level-seed=1337
online-mode=false
max-tick-time=-1
sync-chunk-writes=false
EOF
  # generate WITHOUT freeze and let fluids tick to steady state, so the snapshot has no pending
  # updates — a frozen copy then can't drift in the brief window before /tick freeze applies.
  cat > run/lightbench.properties <<EOF
lightbench.mode=pregen
lightbench.radiusCh=$RADIUS
lightbench.freeze=false
lightbench.settleMs=${SETTLE_MS:-8000}
lightbench.halt=true
EOF
  rm -rf run/mods run/config run/world; mkdir -p run/mods
  echo "== generating canonical '$type' (radius $RADIUS, frozen) =="
  ./gradlew runServer --console=plain --no-daemon >/dev/null 2>&1
  mkdir -p worlds; rm -rf "worlds/$type"; cp -r run/world "worlds/$type"
  echo "   worlds/$type: $(find "worlds/$type" -name '*.mca' 2>/dev/null | wc -l) region files"
}

build flat
build amplified
echo "done — canonical worlds in worlds/ (radius $RADIUS)"
