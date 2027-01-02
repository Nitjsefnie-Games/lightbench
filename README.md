# lightbench

A headless, engine-agnostic benchmark **and correctness gate** for the Minecraft 26.2 light engine
(Fabric). It drives *only* the vanilla `ThreadedLevelLightEngine` API, so it transparently measures
whichever engine is installed — vanilla, or a Starlight-based engine like
[ScalableLux](https://github.com/RelativityMC/ScalableLux) — with no per-engine code.

## What it does

- **Benchmark** (`bench.sh`) — times light work across three scenarios × three engine configs
  (vanilla / ScalableLux `parallelism=1` / ScalableLux `parallelism=N`):
  - **flat / amplified surface** — block-light place/remove + full-chunk relight
  - **roofed box** — a max-height skylight suppressor (break/seal a hole), run at day *and* night
- **Correctness gate** (`verify.sh`) — proves an engine produces **byte-identical light** to vanilla for
  every block. Hashes block-state *and* light value per chunk, so it distinguishes a real light
  difference from a diverged world.

## How it runs

The mod (`dev.lightbench.LightBench`) auto-runs on `SERVER_STARTED` on a headless dedicated server,
executes the configured workload on a worker thread while the server keeps ticking (which pumps the
light engine), writes a CSV, and self-halts. All config is read from `run/lightbench.properties`
(or `-D` system properties).

Key modes: `both` (relight + editstorm), `skyhole` (suppressor), `verify` (correctness hash),
`blockdiff` (dump/diff block types), `pregen` (build a world to snapshot).

## Why worlds are snapshotted (`build-worlds.sh`)

Same-seed regeneration is **not** reproducible — Minecraft feature placement is generation-order
dependent (cascading world-gen / feature spillover), and fluids flow while ticking. So real-terrain
verification generates each world type once, **settles** it, snapshots it, and runs every engine off a
frozen **copy** — the only way to validly compare light on non-flat terrain.

## Usage

The scripts start a Minecraft server, which runs only once you accept the
[Minecraft EULA](https://aka.ms/MinecraftEULA). Read it and, if you agree, put `eula=true` into
`run/eula.txt`. Until then each script stops and says so.

```sh
# correctness gate: prove ScalableLux == vanilla, everywhere
./build-worlds.sh
SLUX_JAR=/path/to/ScalableLux.jar ./verify.sh

# benchmark vanilla vs ScalableLux p1 vs pN, one scenario at a time
export SLUX_JAR=/path/to/ScalableLux.jar
echo 'level-type=minecraft:flat' > run/server.properties
./bench.sh                                       # flat surface
MODE=skyhole RADIUS=8 EDITS=1024 ./bench.sh      # roofed box, day and night
printf 'level-type=minecraft:amplified\nlevel-seed=1337\n' > run/server.properties
./bench.sh                                       # amplified surface
```

`bench.sh` makes a new world of the type in `run/server.properties` for each engine. It prints its
results and writes them to `run/lightbench-results.csv`, which the next run replaces.

Requires JDK 25 (on the `PATH` or in `JAVA_HOME`) and the Minecraft 26.2 Fabric toolchain (Loom).
`SLUX_JAR` is the full path of the engine jar; the scripts empty `run/mods/` themselves.

## Findings

The full write-up is [`report/lightbench-26.2.html`](report/lightbench-26.2.html); download it and
open it in a browser. In short, from three measured rounds on one 24-core machine: on flat ground
ScalableLux places light sources 2.4 times as fast as vanilla on one thread and 7.4 times with
eight. Relighting whole flat chunks is slower than vanilla either way.
