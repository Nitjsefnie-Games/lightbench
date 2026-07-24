# Contributing to lightbench

Issues and pull requests are welcome — especially if your numbers disagree
with ours, or if the correctness gate passed something it should have
caught. This is a benchmark and a byte-identical correctness gate, so a
report that says "your measurement is wrong and here is why" is the most
valuable thing you can send. A benchmark nobody distrusts is a benchmark
nobody has checked.

## LLM and agent contributions are welcome

You may use an LLM or a coding agent to write your contribution. There is
no penalty, no separate review queue, and no expectation that you rewrite
its output by hand. Much of this repo was built that way.

Two conditions, and they are about honesty rather than provenance:

1. **Disclose the model** with a trailer on each commit it authored:

   ```
   Co-Authored-By: <Model Name> <noreply@example.com>
   ```

   e.g. `Co-Authored-By: Claude Opus 4.8 <noreply@anthropic.com>`. One
   primary-author trailer per commit.

2. **Do not submit claims you have not verified.** This matters more here
   than in most repos, because a plausible-looking speedup is very easy to
   generate and very hard to spot as a measurement artifact. Paste the CSV,
   say how many runs, and say what else was running on the machine. "Tests
   pass" or "should be faster" without the numbers is not evidence.

If a maintainer's reply reads like it was drafted by an agent, it probably
was. That is fine in both directions.

## The rules that reject the most patches

| Rule | What it forbids |
|---|---|
| Vanilla API only | Calling into ScalableLux, Starlight, or any engine-specific class. The harness drives only `ThreadedLevelLightEngine` — that is what makes it engine-agnostic. Per-engine special cases defeat the entire design. |
| Snapshotted worlds | Regenerating a world from a seed instead of using `build-worlds.sh` output. Same-seed regeneration is *not* reproducible; feature placement is generation-order dependent, so a regenerated world silently compares two different worlds. |
| Byte-identical gate | Loosening `verify.sh` to a tolerance. It hashes block state *and* light value per chunk precisely so a real light difference cannot be confused with a diverged world. A tolerance makes the gate meaningless. |
| Headless, self-halting | Adding interactive or client-side work to the run path. The mod auto-runs on `SERVER_STARTED`, writes CSV, and halts. |
| Config in properties | Hardcoding a scenario constant instead of reading `run/lightbench.properties` (or the matching `-D` system property). |

## Building and running

Requires **JDK 25** and the Minecraft 26.2 Fabric toolchain (Loom).

```sh
./gradlew build

# correctness gate: prove the installed engine == vanilla, everywhere
./build-worlds.sh
SLUX_JAR=/path/to/ScalableLux.jar ./verify.sh

# benchmark vanilla vs ScalableLux p1 vs pN
SLUX_JAR=/path/to/ScalableLux.jar ./bench.sh
```

Drop the engine jar in via `SLUX_JAR` or into `run/mods/`. Modes are
`both`, `skyhole`, `verify`, `blockdiff`, and `pregen` — see the README for
what each measures.

## Reporting a measurement

If your PR includes numbers, the PR must say:

- how many runs per configuration, and whether the reported figure is the
  median or the mean,
- what else was running on the machine,
- the CPU and the JDK build,
- the world snapshot used.

A single run on a laptop with a browser open is not a result. If a change
is within run-to-run variance, say so — "no measurable difference" is a
perfectly good finding and more useful than a number presented with
unearned confidence.

## Correctness comes first

If a change makes the benchmark faster and `verify.sh` no longer passes,
the change is wrong. That ordering is not negotiable: the gate exists
because a light engine that is fast and subtly incorrect is worse than a
slow one.

## House style

- Java 25, `dev.lightbench` package root.
- Scenario logic on the worker thread; nothing that blocks the server tick,
  since ticking is what pumps the light engine.
- Output is CSV to `report/`. Keep it machine-readable — no prose in the
  data.
- No linter or formatter config. Match the surrounding file.

## Pull requests

Small and single-purpose. Include what changed and why, the gate result,
and — for any performance claim — the numbers and the conditions above. A
bug report that pins down *where* a measurement goes wrong is worth as much
as a patch and is often easier to review.
