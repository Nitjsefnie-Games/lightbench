package dev.lightbench;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Headless light-engine benchmark. Drives ONLY the vanilla ThreadedLevelLightEngine public API
 * (checkBlock via setBlock, lightChunk, waitForPendingTasks) so it transparently measures whichever
 * engine is installed: vanilla, or ScalableLux/Starlight (whose ThreadedLevelLightEngineVanillaInterface
 * subclasses ThreadedLevelLightEngine and overrides those methods).
 *
 * IMPORTANT: light tasks are pumped by the ticking chunk system, so the benchmark runs on its own
 * thread while the server keeps ticking, and interacts with the world through the server executor.
 *
 * Config via system properties (all optional):
 *   lightbench.mode       relight | editstorm | both   (default both)
 *   lightbench.radiusCh   interior half-extent in chunks (default 8 -> 17x17 interior)
 *   lightbench.iterations measured repeats             (default 5)
 *   lightbench.warmup     warmup repeats               (default 2)
 *   lightbench.edits      light sources for editstorm  (default 4096)
 *   lightbench.label      override engine label
 *   lightbench.halt       halt server when done        (default true)
 *   lightbench.out        results csv path             (default run/lightbench-results.csv)
 */
public class LightBench implements ModInitializer {
    public static final String MOD_ID = "lightbench262";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        loadFileConfig(); // run/lightbench.properties -> system properties (if present)
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Thread t = new Thread(() -> {
                try {
                    run(server);
                } catch (Throwable e) {
                    LOGGER.error("[lightbench] benchmark failed", e);
                } finally {
                    if (boolProp("lightbench.halt", true)) {
                        LOGGER.info("[lightbench] halting server");
                        server.halt(false);
                    }
                }
            }, "lightbench");
            t.setDaemon(true);
            t.start();
        });
    }

    private void run(MinecraftServer server) {
        final int radiusCh = intProp("lightbench.radiusCh", 8);
        final int iterations = intProp("lightbench.iterations", 5);
        final int warmup = intProp("lightbench.warmup", 2);
        final int edits = intProp("lightbench.edits", 4096);
        final String mode = System.getProperty("lightbench.mode", "both").toLowerCase(Locale.ROOT);

        final String engineLabel = resolveEngineLabel();
        final int parallelism = resolveParallelism();
        final String mcVersion = FabricLoader.getInstance().getModContainer("minecraft")
                .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("unknown");

        final ServerLevel level = server.overworld();
        final ServerChunkCache chunkSource = level.getChunkSource();
        final ThreadedLevelLightEngine tle = (ThreadedLevelLightEngine) chunkSource.getLightEngine();

        LOGGER.info("[lightbench] engine={} parallelism={} mc={} mode={} radiusCh={} iters={} warmup={} edits={}",
                engineLabel, parallelism, mcVersion, mode, radiusCh, iterations, warmup, edits);

        // Noise control: mob spawning is disabled via server.properties, and time-of-day does NOT
        // recompute stored skylight (only the render brightness multiplier), so no gamerule tweaks
        // are needed to keep the light engine quiet between our explicit workloads.

        // Optionally freeze world ticking BEFORE generating, so fluids (lava/water) never flow and the
        // world state is reproducible — required to verify light on dynamic terrain like amplified.
        if (boolProp("lightbench.freeze", false)) {
            onMain(server, () -> {
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "tick freeze");
                return null;
            });
            LOGGER.info("[lightbench] world ticking FROZEN (/tick freeze)");
        }

        // Pre-generate a region with a 1-chunk border so interior relights have loaded neighbours.
        LOGGER.info("[lightbench] generating region...");
        List<ChunkAccess> interior = pregen(server, level, radiusCh);
        LOGGER.info("[lightbench] region ready: {} interior chunks", interior.size());

        // For building a canonical world: let fluids/blocks tick to steady state (no pending updates)
        // before snapshotting, so a later frozen copy has nothing to settle in the pre-freeze window.
        int settleMs = intProp("lightbench.settleMs", 0);
        if (settleMs > 0) {
            LOGGER.info("[lightbench] settling world for {} ms (fluids reach steady state)...", settleMs);
            try { Thread.sleep(settleMs); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }

        List<String> rows = new ArrayList<>();

        if (mode.equals("relight") || mode.equals("both")) {
            for (int i = 0; i < warmup; i++) relightOnce(server, tle, interior);
            long[] samples = new long[iterations];
            for (int i = 0; i < iterations; i++) {
                samples[i] = relightOnce(server, tle, interior);
                LOGGER.info("[lightbench] relight iter {}/{}: {} ms", i + 1, iterations, samples[i] / 1_000_000);
            }
            rows.add(row(engineLabel, parallelism, mcVersion, "relight", interior.size(), samples));
        }

        if (mode.equals("editstorm") || mode.equals("both")) {
            List<BlockPos> positions = onMain(server, () -> surfacePositions(level, radiusCh, edits));
            Set<Long> touched = touchedChunks(positions);
            LOGGER.info("[lightbench] editstorm: {} light sources across {} chunks", positions.size(), touched.size());
            for (int i = 0; i < warmup; i++) { editStormOnce(server, level, tle, positions, touched, true); editStormOnce(server, level, tle, positions, touched, false); }
            long[] place = new long[iterations];
            long[] remove = new long[iterations];
            for (int i = 0; i < iterations; i++) {
                place[i] = editStormOnce(server, level, tle, positions, touched, true);
                remove[i] = editStormOnce(server, level, tle, positions, touched, false);
                LOGGER.info("[lightbench] editstorm iter {}/{}: place {} ms, remove {} ms",
                        i + 1, iterations, place[i] / 1_000_000, remove[i] / 1_000_000);
            }
            rows.add(row(engineLabel, parallelism, mcVersion, "editstorm-place", positions.size(), place));
            rows.add(row(engineLabel, parallelism, mcVersion, "editstorm-remove", positions.size(), remove));
        }

        // Roofed-box SKYLIGHT suppressor: bedrock roof at max Y over an air column to a bedrock floor.
        // Breaking a hole floods skylight down the whole column (increase); filling re-seals it (decrease).
        // Run during day and night to test whether time-of-day touches the light engine at all.
        if (mode.equals("skyhole")) {
            final int roofY = onMain(server, () -> level.getMaxY() - 1);
            buildRoof(server, level, tle, radiusCh, roofY);
            List<BlockPos> holes = roofHolePositions(radiusCh, roofY, edits);
            // barrier the entire interior — a skylight flood spreads laterally well beyond the hole columns
            Set<Long> touched = new LinkedHashSet<>();
            for (int cx = -radiusCh; cx <= radiusCh; cx++)
                for (int cz = -radiusCh; cz <= radiusCh; cz++)
                    touched.add(ChunkPos.pack(cx, cz));
            LOGGER.info("[lightbench] skyhole: roofY={} holes={} across {} chunks", roofY, holes.size(), touched.size());
            final BlockState air = Blocks.AIR.defaultBlockState();
            final BlockState bedrock = Blocks.BEDROCK.defaultBlockState();

            for (final String phase : new String[]{"day", "night"}) {
                onMain(server, () -> {
                    server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "time set " + phase);
                    return null;
                });
                applyAndSettle(server, level, tle, holes, touched, bedrock); // start sealed
                for (int i = 0; i < warmup; i++) {
                    applyAndSettle(server, level, tle, holes, touched, air);
                    applyAndSettle(server, level, tle, holes, touched, bedrock);
                }
                long[] brk = new long[iterations], fil = new long[iterations];
                for (int i = 0; i < iterations; i++) {
                    brk[i] = applyAndSettle(server, level, tle, holes, touched, air);
                    fil[i] = applyAndSettle(server, level, tle, holes, touched, bedrock);
                    LOGGER.info("[lightbench] skyhole {} iter {}/{}: break {} ms, fill {} ms",
                            phase, i + 1, iterations, brk[i] / 1_000_000, fil[i] / 1_000_000);
                }
                rows.add(row(engineLabel, parallelism, mcVersion, "skyhole-break-" + phase, holes.size(), brk));
                rows.add(row(engineLabel, parallelism, mcVersion, "skyhole-fill-" + phase, holes.size(), fil));
            }
        }

        // Correctness check: hash every block's (block-light, sky-light) value over the region so two
        // engines (or a before/after optimisation) can be proven to produce IDENTICAL lighting.
        if (mode.equals("verify")) {
            runVerify(server, level, tle, radiusCh, edits, engineLabel, parallelism, interior);
        }

        // Diagnostic: dump block-TYPE ids for the region (run 1), then diff against that dump (run 2)
        // to see exactly which blocks changed and the orig->new type pairs (e.g. lava -> air).
        if (mode.equals("blockdiff")) {
            runBlockDiff(server, level, radiusCh);
        }

        if (!rows.isEmpty()) writeCsv(rows);
        LOGGER.info("[lightbench] DONE");
        for (String r : rows) LOGGER.info("[lightbench] RESULT {}", r);
    }

    // ---- workloads ------------------------------------------------------------------------------

    /** Force a full relight of every interior chunk; time until all complete. */
    private long relightOnce(MinecraftServer server, ThreadedLevelLightEngine tle, List<ChunkAccess> interior) {
        long t0 = System.nanoTime();
        List<CompletableFuture<ChunkAccess>> futs = onMain(server, () -> {
            List<CompletableFuture<ChunkAccess>> l = new ArrayList<>(interior.size());
            for (ChunkAccess c : interior) l.add(tle.lightChunk(c, false));
            return l;
        });
        CompletableFuture.allOf(futs.toArray(new CompletableFuture[0])).join();
        return System.nanoTime() - t0;
    }

    /** Set every position to {@code state}, then time until light settles across all touched chunks. */
    private long applyAndSettle(MinecraftServer server, ServerLevel level, ThreadedLevelLightEngine tle,
                               List<BlockPos> positions, Set<Long> touched, BlockState state) {
        long t0 = System.nanoTime();
        onMain(server, () -> {
            for (BlockPos p : positions) level.setBlock(p, state, 2 /* UPDATE_CLIENTS, avoids extra neighbour work */);
            return null;
        });
        List<CompletableFuture<?>> futs = onMain(server, () -> {
            List<CompletableFuture<?>> l = new ArrayList<>(touched.size());
            for (long key : touched) l.add(tle.waitForPendingTasks(ChunkPos.getX(key), ChunkPos.getZ(key)));
            return l;
        });
        CompletableFuture.allOf(futs.toArray(new CompletableFuture[0])).join();
        return System.nanoTime() - t0;
    }

    private long editStormOnce(MinecraftServer server, ServerLevel level, ThreadedLevelLightEngine tle,
                               List<BlockPos> positions, Set<Long> touched, boolean place) {
        return applyAndSettle(server, level, tle, positions, touched,
                (place ? Blocks.GLOWSTONE : Blocks.AIR).defaultBlockState());
    }

    // ---- setup helpers --------------------------------------------------------------------------

    private List<ChunkAccess> pregen(MinecraftServer server, ServerLevel level, int radiusCh) {
        int border = radiusCh + 1;
        // generate + force-load the full region (interior + 1 border ring)
        onMain(server, () -> {
            for (int cx = -border; cx <= border; cx++) {
                for (int cz = -border; cz <= border; cz++) {
                    level.getChunk(cx, cz); // blocks, generates to FULL
                    level.setChunkForced(cx, cz, true);
                }
            }
            return null;
        });
        // collect interior chunk references on the main thread
        return onMain(server, () -> {
            List<ChunkAccess> l = new ArrayList<>();
            for (int cx = -radiusCh; cx <= radiusCh; cx++) {
                for (int cz = -radiusCh; cz <= radiusCh; cz++) {
                    l.add(level.getChunk(cx, cz));
                }
            }
            return l;
        });
    }

    /** Light sources placed ON the terrain surface (torch-on-ground), one per column.
     *  Valid on any world type, and on real terrain the light interacts with occluding geometry.
     *  Must be called on the main thread (reads the world heightmap). */
    private List<BlockPos> surfacePositions(ServerLevel level, int radiusCh, int max) {
        int half = radiusCh * 16 - 8;  // stay strictly inside the forced region
        int spacing = 2;               // horizontal spacing between surface light sources
        List<BlockPos> out = new ArrayList<>();
        outer:
        for (int x = -half; x <= half; x += spacing) {
            for (int z = -half; z <= half; z += spacing) {
                int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z); // first air above the surface
                out.add(new BlockPos(x, y, z));
                if (out.size() >= max) break outer;
            }
        }
        return out;
    }

    /** Seal the interior region with a solid bedrock roof at {@code roofY}; settle the resulting
     *  (large) skylight decrease before any measurement. */
    private void buildRoof(MinecraftServer server, ServerLevel level, ThreadedLevelLightEngine tle,
                           int radiusCh, int roofY) {
        int half = radiusCh * 16; // cover the interior columns
        List<BlockPos> roof = new ArrayList<>();
        for (int x = -half; x <= half; x++) {
            for (int z = -half; z <= half; z++) {
                roof.add(new BlockPos(x, roofY, z));
            }
        }
        long t = applyAndSettle(server, level, tle, roof, touchedChunks(roof), Blocks.BEDROCK.defaultBlockState());
        LOGGER.info("[lightbench] roof sealed: {} blocks at y={} ({} ms to settle)", roof.size(), roofY, t / 1_000_000);
    }

    /** Grid of roof positions to punch/seal, one per column, kept inside the sealed roof. */
    private List<BlockPos> roofHolePositions(int radiusCh, int roofY, int max) {
        int half = radiusCh * 16 - 16; // keep holes away from the roof edge
        int spacing = 8;
        List<BlockPos> out = new ArrayList<>();
        outer:
        for (int x = -half; x <= half; x += spacing) {
            for (int z = -half; z <= half; z += spacing) {
                out.add(new BlockPos(x, roofY, z));
                if (out.size() >= max) break outer;
            }
        }
        return out;
    }

    private Set<Long> touchedChunks(List<BlockPos> positions) {
        Set<Long> s = new LinkedHashSet<>();
        for (BlockPos p : positions) s.add(ChunkPos.pack(p.getX() >> 4, p.getZ() >> 4));
        return s;
    }

    // ---- plumbing -------------------------------------------------------------------------------

    /** Run a supplier on the server main thread; block the (benchmark) caller until it returns. */
    private static <T> T onMain(MinecraftServer server, Supplier<T> s) {
        return CompletableFuture.supplyAsync(s, server).join();
    }

    private String resolveEngineLabel() {
        String override = System.getProperty("lightbench.label");
        if (override != null && !override.isBlank()) return override;
        return FabricLoader.getInstance().isModLoaded("scalablelux") ? "scalablelux"
                : (FabricLoader.getInstance().isModLoaded("starlight") ? "starlight" : "vanilla");
    }

    private int resolveParallelism() {
        if (!FabricLoader.getInstance().isModLoaded("scalablelux")) return 1;
        Path p = FabricLoader.getInstance().getConfigDir().resolve("scalablelux.properties");
        if (Files.isRegularFile(p)) {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(p)) {
                props.load(in);
                String v = props.getProperty("parallelism");
                if (v != null) return Integer.parseInt(v.trim());
            } catch (IOException | NumberFormatException ignored) {
            }
        }
        return Math.max(1, Runtime.getRuntime().availableProcessors() / 3); // ScalableLux default
    }

    private String row(String engine, int parallelism, String mc, String workload, int units, long[] samplesNs) {
        long[] s = samplesNs.clone();
        java.util.Arrays.sort(s);
        long median = s[s.length / 2];
        long p90 = s[(int) Math.min(s.length - 1, Math.round((s.length - 1) * 0.90))];
        long min = s[0];
        long max = s[s.length - 1];
        double medMs = median / 1_000_000.0;
        double perUnitUs = (median / 1000.0) / Math.max(1, units);
        return String.format(Locale.ROOT,
                "%s,%d,%s,%s,%d,%.3f,%.3f,%.3f,%.3f,%.3f",
                engine, parallelism, mc, workload, units,
                medMs, perUnitUs, min / 1_000_000.0, max / 1_000_000.0, p90 / 1_000_000.0);
    }

    /** Hash the effective light value of every block in the region so two engines (or a before/after
     *  optimisation) can be proven to light identically. Optionally exercises a workload first, and
     *  compares against a reference dump if one is supplied. */
    private void runVerify(MinecraftServer server, ServerLevel level, ThreadedLevelLightEngine tle,
                           int radiusCh, int edits, String engineLabel, int parallelism, List<ChunkAccess> interior) {
        final String vw = System.getProperty("lightbench.verifyWorkload", "none").toLowerCase(Locale.ROOT);
        LOGGER.info("[lightbench] verify: exercising workload='{}' before hashing", vw);

        if (vw.equals("place")) {
            List<BlockPos> pos = onMain(server, () -> surfacePositions(level, radiusCh, edits));
            applyAndSettle(server, level, tle, pos, touchedChunks(pos), Blocks.GLOWSTONE.defaultBlockState());
        } else if (vw.equals("remove")) {
            List<BlockPos> pos = onMain(server, () -> surfacePositions(level, radiusCh, edits));
            Set<Long> t = touchedChunks(pos);
            applyAndSettle(server, level, tle, pos, t, Blocks.GLOWSTONE.defaultBlockState());
            applyAndSettle(server, level, tle, pos, t, Blocks.AIR.defaultBlockState());
        } else if (vw.equals("relight")) {
            List<CompletableFuture<ChunkAccess>> futs = onMain(server, () -> {
                List<CompletableFuture<ChunkAccess>> l = new ArrayList<>(interior.size());
                for (ChunkAccess c : interior) l.add(tle.lightChunk(c, false));
                return l;
            });
            CompletableFuture.allOf(futs.toArray(new CompletableFuture[0])).join();
        } else if (vw.equals("skyhole")) {
            final int roofY = onMain(server, () -> level.getMaxY() - 1);
            buildRoof(server, level, tle, radiusCh, roofY);
            List<BlockPos> holes = roofHolePositions(radiusCh, roofY, edits);
            Set<Long> touched = new LinkedHashSet<>();
            for (int cx = -radiusCh; cx <= radiusCh; cx++)
                for (int cz = -radiusCh; cz <= radiusCh; cz++)
                    touched.add(ChunkPos.pack(cx, cz));
            applyAndSettle(server, level, tle, holes, touched, Blocks.AIR.defaultBlockState());
        }

        final int minY = onMain(server, level::getMinY);
        final int maxY = onMain(server, level::getMaxY);

        // per-chunk FNV-1a 64: [0] effective light (blockLight<<4|skyLight), [1] block-state palette id.
        // getLightValue treats an absent section as 0, so engine representation diffs don't false-positive.
        // Hashing block-state too lets us tell "the WORLD moved (e.g. lava flowed)" from "light differs".
        TreeMap<Long, long[]> hashes = onMain(server, () -> {
            LayerLightEventListener blockL = tle.getLayerListener(LightLayer.BLOCK);
            LayerLightEventListener skyL = tle.getLayerListener(LightLayer.SKY);
            BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
            TreeMap<Long, long[]> h = new TreeMap<>();
            for (int cx = -radiusCh; cx <= radiusCh; cx++) {
                for (int cz = -radiusCh; cz <= radiusCh; cz++) {
                    long lf = 0xcbf29ce484222325L, bf = 0xcbf29ce484222325L;
                    int baseX = cx << 4, baseZ = cz << 4;
                    for (int dx = 0; dx < 16; dx++) {
                        for (int dz = 0; dz < 16; dz++) {
                            for (int y = minY; y <= maxY; y++) {
                                p.set(baseX + dx, y, baseZ + dz);
                                int v = (blockL.getLightValue(p) << 4) | skyL.getLightValue(p);
                                lf = (lf ^ (v & 0xff)) * 0x100000001b3L;
                                int bid = Block.getId(level.getBlockState(p));
                                bf = (bf ^ (bid & 0xff)) * 0x100000001b3L;
                                bf = (bf ^ ((bid >>> 8) & 0xff)) * 0x100000001b3L;
                            }
                        }
                    }
                    h.put(ChunkPos.pack(cx, cz), new long[]{lf, bf});
                }
            }
            return h;
        });

        long lightGlobal = foldGlobal(hashes, 0);
        long blockGlobal = foldGlobal(hashes, 1);

        String tag = engineLabel + "-p" + parallelism + (vw.equals("none") ? "" : "-" + vw);
        Path out = Path.of("lightcheck-" + tag + ".txt");
        writeCheck(out, lightGlobal, blockGlobal, hashes, radiusCh, minY, maxY, vw);
        LOGGER.info("[lightbench] VERIFY engine={} p{} workload={} chunks={} light={} blocks={} -> {}",
                engineLabel, parallelism, vw, hashes.size(),
                Long.toHexString(lightGlobal), Long.toHexString(blockGlobal), out.toAbsolutePath());

        String ref = System.getProperty("lightbench.verifyRef", "");
        if (!ref.isBlank() && Files.isRegularFile(Path.of(ref))) {
            compareCheck(Path.of(ref), lightGlobal, blockGlobal, hashes);
        }
    }

    private static long foldGlobal(TreeMap<Long, long[]> hashes, int idx) {
        long g = 0xcbf29ce484222325L;
        for (long[] v : hashes.values())
            for (int s = 0; s < 64; s += 8)
                g = (g ^ ((v[idx] >>> s) & 0xff)) * 0x100000001b3L;
        return g;
    }

    private void writeCheck(Path out, long lightGlobal, long blockGlobal, TreeMap<Long, long[]> hashes,
                            int radiusCh, int minY, int maxY, String vw) {
        StringBuilder sb = new StringBuilder();
        sb.append("# lightbench verify · radius ").append(radiusCh).append(" · yRange ").append(minY)
          .append("..").append(maxY).append(" · workload ").append(vw).append('\n');
        sb.append("blocks ").append(Long.toHexString(blockGlobal)).append('\n');
        sb.append("global ").append(Long.toHexString(lightGlobal)).append('\n');
        for (Map.Entry<Long, long[]> e : hashes.entrySet()) {
            sb.append(ChunkPos.getX(e.getKey())).append(' ').append(ChunkPos.getZ(e.getKey()))
              .append(' ').append(Long.toHexString(e.getValue()[0]))
              .append(' ').append(Long.toHexString(e.getValue()[1])).append('\n');
        }
        try {
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("[lightbench] failed writing {}", out, e);
        }
    }

    private void compareCheck(Path ref, long lightGlobal, long blockGlobal, TreeMap<Long, long[]> hashes) {
        try {
            long refLight = -1, refBlocks = -1;
            Map<Long, long[]> refChunks = new java.util.HashMap<>();
            for (String line : Files.readAllLines(ref, StandardCharsets.UTF_8)) {
                if (line.startsWith("global ")) refLight = Long.parseUnsignedLong(line.substring(7).trim(), 16);
                else if (line.startsWith("blocks ")) refBlocks = Long.parseUnsignedLong(line.substring(7).trim(), 16);
                else if (!line.isEmpty() && (Character.isDigit(line.charAt(0)) || line.charAt(0) == '-')) {
                    String[] t = line.trim().split("\\s+");
                    if (t.length == 4) refChunks.put(ChunkPos.pack(Integer.parseInt(t[0]), Integer.parseInt(t[1])),
                            new long[]{Long.parseUnsignedLong(t[2], 16), Long.parseUnsignedLong(t[3], 16)});
                }
            }
            // A light comparison is only meaningful if the WORLD (block-state) is identical.
            if (refBlocks != blockGlobal) {
                int bdiff = 0;
                StringBuilder where = new StringBuilder();
                for (Map.Entry<Long, long[]> e : hashes.entrySet()) {
                    long[] r = refChunks.get(e.getKey());
                    if (r == null || r[1] != e.getValue()[1]) {
                        bdiff++;
                        if (bdiff <= 8) where.append(" (").append(ChunkPos.getX(e.getKey())).append(',')
                                .append(ChunkPos.getZ(e.getKey())).append(')');
                    }
                }
                LOGGER.warn("[lightbench] VERIFY INCONCLUSIVE — WORLD DIVERGED from {} in {} chunk(s):{}{} "
                                + "(block-state differs — e.g. fluids flowed; light not comparable. Use lightbench.freeze=true)",
                        ref.getFileName(), bdiff, where, bdiff > 8 ? " ..." : "");
                return;
            }
            if (refLight == lightGlobal) {
                LOGGER.info("[lightbench] VERIFY PASS — light IDENTICAL to reference {} (light {}, blocks match)",
                        ref.getFileName(), Long.toHexString(lightGlobal));
                return;
            }
            int diffs = 0;
            StringBuilder where = new StringBuilder();
            for (Map.Entry<Long, long[]> e : hashes.entrySet()) {
                long[] r = refChunks.get(e.getKey());
                if (r == null || r[0] != e.getValue()[0]) {
                    diffs++;
                    if (diffs <= 10) where.append(" (").append(ChunkPos.getX(e.getKey())).append(',')
                            .append(ChunkPos.getZ(e.getKey())).append(')');
                }
            }
            LOGGER.error("[lightbench] VERIFY FAIL — blocks match but LIGHT differs from {} in {} chunk(s):{}{}",
                    ref.getFileName(), diffs, where, diffs > 10 ? " ..." : "");
        } catch (IOException | NumberFormatException e) {
            LOGGER.error("[lightbench] failed reading reference {}", ref, e);
        }
    }

    /** Capture block-TYPE ids for the whole region in canonical order. First run (no blockRef) writes
     *  the dump; a later run with lightbench.blockRef set diffs against it and reports the orig->new
     *  block-type pairs at every changed position. Answers "what actually moved between two worlds?". */
    private void runBlockDiff(MinecraftServer server, ServerLevel level, int radiusCh) {
        final int minY = onMain(server, level::getMinY);
        final int maxY = onMain(server, level::getMaxY);

        int[] ids = onMain(server, () -> {
            BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
            int[] a = new int[(2 * radiusCh + 1) * (2 * radiusCh + 1) * 256 * (maxY - minY + 1)];
            int i = 0;
            for (int cx = -radiusCh; cx <= radiusCh; cx++) {
                for (int cz = -radiusCh; cz <= radiusCh; cz++) {
                    int bx = cx << 4, bz = cz << 4;
                    for (int dx = 0; dx < 16; dx++)
                        for (int dz = 0; dz < 16; dz++)
                            for (int y = minY; y <= maxY; y++) {
                                p.set(bx + dx, y, bz + dz);
                                a[i++] = BuiltInRegistries.BLOCK.getId(level.getBlockState(p).getBlock());
                            }
                }
            }
            return a;
        });

        String ref = System.getProperty("lightbench.blockRef", "");
        Path refP = ref.isBlank() ? null : Path.of(ref);
        if (refP == null || !Files.isRegularFile(refP)) {
            Path out = Path.of(System.getProperty("lightbench.blockOut", "blocks-ref.bin"));
            writeInts(out, ids);
            LOGGER.info("[lightbench] blockdiff: wrote {} block ids -> {}", ids.length, out.toAbsolutePath());
            return;
        }

        int[] refIds = readInts(refP, ids.length);
        if (refIds == null) {
            LOGGER.error("[lightbench] blockdiff: reference {} length != {} — regenerate with same radius", refP, ids.length);
            return;
        }
        Map<Long, int[]> pairs = new java.util.HashMap<>();   // (refId<<20 | curId) -> count
        List<String> samples = new ArrayList<>();
        int total = 0, i = 0;
        int minDiffY = Integer.MAX_VALUE, maxDiffY = Integer.MIN_VALUE;
        for (int cx = -radiusCh; cx <= radiusCh; cx++) {
            for (int cz = -radiusCh; cz <= radiusCh; cz++) {
                int bx = cx << 4, bz = cz << 4;
                for (int dx = 0; dx < 16; dx++)
                    for (int dz = 0; dz < 16; dz++)
                        for (int y = minY; y <= maxY; y++, i++) {
                            int r = refIds[i], c = ids[i];
                            if (r != c) {
                                total++;
                                if (y < minDiffY) minDiffY = y;
                                if (y > maxDiffY) maxDiffY = y;
                                pairs.computeIfAbsent(((long) r << 20) | c, k -> new int[1])[0]++;
                                if (samples.size() < 12) samples.add("(" + (bx + dx) + "," + y + "," + (bz + dz) + ")");
                            }
                        }
            }
        }
        LOGGER.info("[lightbench] blockdiff: {} of {} positions differ vs {}", total, ids.length, refP.getFileName());
        LOGGER.info("[lightbench] world Y range [{}..{}] · differing blocks span Y [{}..{}]",
                minY, maxY, total == 0 ? 0 : minDiffY, total == 0 ? 0 : maxDiffY);
        pairs.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]))
                .limit(30)
                .forEach(e -> {
                    String rn = BuiltInRegistries.BLOCK.getKey(BuiltInRegistries.BLOCK.byId((int) (e.getKey() >> 20))).toString();
                    String cn = BuiltInRegistries.BLOCK.getKey(BuiltInRegistries.BLOCK.byId((int) (e.getKey() & 0xFFFFF))).toString();
                    LOGGER.info("[lightbench]   {} -> {} : {}", rn, cn, e.getValue()[0]);
                });
        LOGGER.info("[lightbench] blockdiff sample positions: {}", samples);
    }

    private void writeInts(Path out, int[] a) {
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(out)))) {
            o.writeInt(a.length);
            for (int v : a) o.writeInt(v);
        } catch (IOException e) {
            LOGGER.error("[lightbench] failed writing {}", out, e);
        }
    }

    private int[] readInts(Path in, int expectLen) {
        try (DataInputStream d = new DataInputStream(new BufferedInputStream(Files.newInputStream(in)))) {
            int n = d.readInt();
            if (n != expectLen) return null;
            int[] a = new int[n];
            for (int i = 0; i < n; i++) a[i] = d.readInt();
            return a;
        } catch (IOException e) {
            LOGGER.error("[lightbench] failed reading {}", in, e);
            return null;
        }
    }

    private void writeCsv(List<String> rows) {
        Path out = Path.of(System.getProperty("lightbench.out", "lightbench-results.csv"));
        String header = "engine,parallelism,mc,workload,units,median_ms,per_unit_us,min_ms,max_ms,p90_ms\n";
        try {
            boolean fresh = !Files.exists(out);
            StringBuilder sb = new StringBuilder();
            if (fresh) sb.append(header);
            for (String r : rows) sb.append(r).append('\n');
            Files.writeString(out, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            LOGGER.info("[lightbench] wrote {} rows to {}", rows.size(), out.toAbsolutePath());
        } catch (IOException e) {
            LOGGER.error("[lightbench] failed writing csv", e);
        }
    }

    /** If run/lightbench.properties exists, copy its keys into System properties (unless already set on the JVM). */
    private void loadFileConfig() {
        Path p = Path.of("lightbench.properties");
        if (!Files.isRegularFile(p)) return;
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(p)) {
            props.load(in);
            for (String name : props.stringPropertyNames()) {
                if (System.getProperty(name) == null) {
                    System.setProperty(name, props.getProperty(name));
                }
            }
            LOGGER.info("[lightbench] loaded config from {}", p.toAbsolutePath());
        } catch (IOException e) {
            LOGGER.error("[lightbench] failed to read {}", p, e);
        }
    }

    private static int intProp(String key, int def) {
        try { return Integer.parseInt(System.getProperty(key, Integer.toString(def)).trim()); }
        catch (NumberFormatException e) { return def; }
    }

    private static boolean boolProp(String key, boolean def) {
        String v = System.getProperty(key);
        return v == null ? def : v.trim().equalsIgnoreCase("true");
    }
}
