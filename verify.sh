#!/usr/bin/env bash
# Correctness gate on COPIES of canonical frozen worlds (run build-worlds.sh first).
# Each run restores a fresh copy of worlds/<type> and freezes ticking, so terrain is byte-identical
# across engines — the only way to validly compare light on non-flat (real-terrain) worlds, since
# same-seed regeneration is non-deterministic (feature spillover) and fluids flow while ticking.
# Vanilla writes the reference; ScalableLux p1/p8 are compared in-process (VERIFY PASS/FAIL/INCONCLUSIVE).
set -uo pipefail
cd "$(dirname "$0")"
mkdir -p run
if ! grep -qi '^eula=true' run/eula.txt 2>/dev/null; then
  echo "The Minecraft server runs only once you accept its EULA: read https://aka.ms/MinecraftEULA and, if you agree, put eula=true into run/eula.txt" >&2
  exit 1
fi
JAR="${SLUX_JAR:-/c/Users/zmatek/AppData/Local/Temp/claude/C--Users-zmatek-IdeaProjects/8bd43ebe-14bd-48da-815d-dd08c8218181/scratchpad/mods/ScalableLux-fabric-0.3.0-alpha.0.3.jar}"
RADIUS="${RADIUS:-6}"
EDITS="${EDITS:-1024}"

# world comes from a copied canonical dir, so level-type here is irrelevant (level.dat wins)
cat > run/server.properties <<'EOF'
online-mode=false
max-tick-time=-1
sync-chunk-writes=false
EOF

write_cfg () {   # $1 workload  $2 ref
  cat > run/lightbench.properties <<EOF
lightbench.mode=verify
lightbench.radiusCh=$RADIUS
lightbench.edits=$EDITS
lightbench.verifyWorkload=$1
lightbench.verifyRef=$2
lightbench.freeze=true
lightbench.halt=true
EOF
}

run_engine () { # $1 par  $2 usejar  $3 ref  $4 workload  $5 world
  rm -rf run/mods run/config; mkdir -p run/mods run/config
  if [ "$2" = yes ]; then cp "$JAR" run/mods/; printf 'parallelism=%s\n' "$1" > run/config/scalablelux.properties; fi
  rm -rf run/world; cp -r "worlds/$5" run/world           # fresh copy of canonical terrain
  write_cfg "$4" "$3"
  ./gradlew runServer --console=plain --no-daemon 2>&1 | tr -d '\r' | grep -aoE 'VERIFY (PASS|FAIL|INCONCLUSIVE)' | tail -1
}

SUMMARY=()
group () {       # $1 world  $2 workload
  local world="$1" wl="$2" ref="lightcheck-vanilla-p1-${wl}.txt"
  if [ ! -d "worlds/$world" ]; then echo "  MISSING worlds/$world — run ./build-worlds.sh first" >&2; return; fi
  rm -f "run/$ref"
  echo "###### $world / $wl ######" >&2
  run_engine 1 no "" "$wl" "$world" >/dev/null            # vanilla writes the reference
  local p1 p8
  p1="$(run_engine 1 yes "$ref" "$wl" "$world")"
  p8="$(run_engine 8 yes "$ref" "$wl" "$world")"
  printf '  %-18s p1: %-14s p8: %s\n' "$world/$wl" "${p1:-<none>}" "${p8:-<none>}" >&2
  SUMMARY+=("$(printf '%-18s | p1 %-13s | p8 %s' "$world/$wl" "${p1:-<none>}" "${p8:-<none>}")")
  for f in run/lightcheck-*-"${wl}".txt; do [ -e "$f" ] && mv "$f" "run/$(basename "$f" .txt)-${world}.txt"; done
}

rm -f run/lightcheck-*.txt
for wl in place remove relight; do group flat "$wl"; done
group flat skyhole
for wl in place remove relight; do group amplified "$wl"; done

echo
echo "============ CORRECTNESS SUMMARY (copy-based, frozen) ============"
printf '%s\n' "${SUMMARY[@]}"
