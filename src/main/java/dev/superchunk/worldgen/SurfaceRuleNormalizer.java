package dev.superchunk.worldgen;

import dev.superchunk.mixin.ISurfaceBiomeConditionAccess;
import dev.superchunk.mixin.ISurfaceNotSourceAccess;
import dev.superchunk.mixin.ISurfaceSequenceSourceAccess;
import dev.superchunk.mixin.ISurfaceTestRuleSourceAccess;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Specializes vanilla {@link SurfaceRules.RuleSource} trees per chunk using the finite biome set
 * of the chunk and its 1-quart Voronoi border.
 *
 * <p>Partial evaluation + structural canonicalization removes inactive biome branches so the
 * downstream surface analysis ({@code DeepSurfaceRules}, {@code DeepSurfacePass},
 * {@code CeilingDepth}) can classify pure vanilla rules instead of answering {@code UNKNOWN} on
 * every biome test. Only nodes built with the public {@link SurfaceRules} factories are rewritten;
 * any other (modded) rule source passes through untouched, so the table can only gain answers,
 * never lose correctness.
 *
 * <p>Ported from gpu-pregenerator's {@code dev.gpupregen.core.SurfaceRuleNormalizer} (MIT,
 * clean-room, by James-bb-ALT), vanilla-only slice: the TerraBlender / Lithostitched / Blueprint /
 * Citadel wrappers and most telemetry were cut, and the record reads use SuperChunk's Mixin
 * accessors ({@code ISurface*Access}) instead of the original reflection. The Mixin accessors are
 * the primary path in the game; the reflective record-component reads kept here are a fallback for
 * the standalone regression test, where mixins are not applied (see {@link RuleAccess}).
 *
 * <p>Kill switch: {@code -Dsuperchunk.worldgen.surfaceRuleNormalize} (default {@code false}).
 * With the flag off, {@link #specializeForChunk} returns the original root untouched
 * (byte-identical behaviour). Any failure — missing neighbours, a null region, a different centre
 * chunk, or any exception — also returns the original root intact.
 */
public final class SurfaceRuleNormalizer {

    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-Surface");

    /** Kill switch: off by default; enable explicitly with {@code -Dsuperchunk.worldgen.surfaceRuleNormalize=true}. */
    public static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("superchunk.worldgen.surfaceRuleNormalize", "false"));

    private static final int MAX_DEPTH = 64;

    private static final Comparator<ResourceKey<Biome>> BIOME_KEY_ORDER =
            Comparator.comparing(ResourceKey::location);

    private static final Map<SurfaceRules.RuleSource, RootCache> ROOT_CACHES =
            Collections.synchronizedMap(new IdentityHashMap<>());

    private static final AtomicLong SPECIALIZED_CHUNKS = new AtomicLong();
    private static final AtomicLong FALLBACK_CHUNKS = new AtomicLong();
    private static final AtomicInteger LOGGED_WARN_COUNT = new AtomicInteger();
    private static final AtomicInteger LOGGED_FIRST_SPEC = new AtomicInteger();

    /**
     * Class objects for the vanilla rule/condition nodes, resolved from the public
     * {@link SurfaceRules} factories (no reflection on fields), plus the reflective
     * record-component reads used only when mixins are not applied.
     *
     * <p>In the game the Mixin accessors ({@code ISurfaceSequenceSourceAccess},
     * {@code ISurfaceTestRuleSourceAccess}, {@code ISurfaceNotSourceAccess},
     * {@code ISurfaceBiomeConditionAccess}) are the primary path: the accessor interface is mixed
     * into the package-private record class, so an {@code instanceof} check selects it. The
     * standalone regression test runs without mixins, so the same reads fall back to the record
     * accessors resolved here. If a reflective handle fails to resolve, the fallback for that read
     * throws and {@link #specializeForChunk} returns the original root (safe fallback).
     */
    private static final class RuleAccess {
        static final Class<?> BLOCK_CLASS;
        static final Class<?> SEQUENCE_CLASS;
        static final Class<?> TEST_CLASS;
        static final Class<?> NOT_CLASS;
        static final Class<?> BIOME_COND_CLASS;

        static final Method SEQUENCE_ACCESSOR;
        static final Method TEST_IF_TRUE_ACCESSOR;
        static final Method TEST_THEN_RUN_ACCESSOR;
        static final Method NOT_TARGET_ACCESSOR;
        static final Field BIOME_LIST_FIELD;
        static final SurfaceRules.RuleSource EMPTY_RULE;

        static {
            SurfaceRules.RuleSource blockSample = SurfaceRules.state(Blocks.STONE.defaultBlockState());
            BLOCK_CLASS = blockSample.getClass();

            SurfaceRules.RuleSource seqSample = SurfaceRules.sequence(blockSample, blockSample);
            SEQUENCE_CLASS = seqSample.getClass();

            SurfaceRules.ConditionSource steepSample = SurfaceRules.steep();
            SurfaceRules.RuleSource testSample = SurfaceRules.ifTrue(steepSample, seqSample);
            TEST_CLASS = testSample.getClass();

            SurfaceRules.ConditionSource notSample = SurfaceRules.not(steepSample);
            NOT_CLASS = notSample.getClass();

            SurfaceRules.ConditionSource biomeSample = SurfaceRules.isBiome();
            BIOME_COND_CLASS = biomeSample.getClass();

            EMPTY_RULE = SurfaceRules.ifTrue(
                    SurfaceRules.verticalGradient(
                            "superchunk:empty",
                            VerticalAnchor.aboveBottom(-100),
                            VerticalAnchor.aboveBottom(-99)),
                    SurfaceRules.bandlands());

            SEQUENCE_ACCESSOR = recordAccessor(SEQUENCE_CLASS, 0);
            TEST_IF_TRUE_ACCESSOR = recordAccessor(TEST_CLASS, 0);
            TEST_THEN_RUN_ACCESSOR = recordAccessor(TEST_CLASS, 1);
            NOT_TARGET_ACCESSOR = recordAccessor(NOT_CLASS, 0);
            BIOME_LIST_FIELD = biomeListField(BIOME_COND_CLASS);
        }

        private static Method recordAccessor(Class<?> recordClass, int componentIndex) {
            try {
                RecordComponent[] comps = recordClass.getRecordComponents();
                if (comps == null || componentIndex >= comps.length) {
                    return null;
                }
                Method accessor = comps[componentIndex].getAccessor();
                accessor.setAccessible(true);
                return accessor;
            } catch (Throwable t) {
                return null;
            }
        }

        private static Field biomeListField(Class<?> biomeCondClass) {
            try {
                for (Field f : biomeCondClass.getDeclaredFields()) {
                    if (f.getType() == List.class) {
                        f.setAccessible(true);
                        return f;
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        private RuleAccess() {
        }
    }

    private static final class CachedResult {
        final SurfaceRules.RuleSource rule;
        final int nodeCount;

        CachedResult(SurfaceRules.RuleSource rule, int nodeCount) {
            this.rule = rule;
            this.nodeCount = nodeCount;
        }
    }

    private static final class RootCache {
        final int originalNodeCount;
        final ConcurrentHashMap<Set<ResourceKey<Biome>>, CachedResult> byBiomeSet = new ConcurrentHashMap<>();
        final ConcurrentHashMap<SurfaceRules.RuleSource, SurfaceRules.RuleSource> canonicalTrees = new ConcurrentHashMap<>();

        RootCache(int originalNodeCount) {
            this.originalNodeCount = originalNodeCount;
        }
    }

    private static final class CondResult {
        static final CondResult ALWAYS_TRUE = new CondResult(null, Collections.emptySet(), false);
        static final CondResult ALWAYS_FALSE = new CondResult(null, Collections.emptySet(), false);

        final SurfaceRules.ConditionSource cond;
        final Set<ResourceKey<Biome>> narrowBiomes;
        final boolean isExactBiomeSet;

        CondResult(SurfaceRules.ConditionSource cond, Set<ResourceKey<Biome>> narrowBiomes, boolean isExactBiomeSet) {
            this.cond = cond;
            this.narrowBiomes = narrowBiomes;
            this.isExactBiomeSet = isExactBiomeSet;
        }

        static CondResult reduced(
                SurfaceRules.ConditionSource cond,
                Set<ResourceKey<Biome>> narrowBiomes,
                boolean isExactBiomeSet
        ) {
            return new CondResult(cond, narrowBiomes, isExactBiomeSet);
        }
    }

    private SurfaceRuleNormalizer() {
    }

    /**
     * Returns a specialized, cached, structurally canonical {@link SurfaceRules.RuleSource} tailored
     * to the biomes present in {@code chunk} and its 1-quart Voronoi border in {@code region}.
     * Falls back cleanly to {@code root} when the flag is off, borders are unavailable, or any
     * error occurs.
     */
    public static SurfaceRules.RuleSource specializeForChunk(
            SurfaceRules.RuleSource root,
            WorldGenRegion region,
            ChunkAccess chunk
    ) {
        if (root == null) {
            return null;
        }
        if (!ENABLED) {
            return root;
        }
        if (region == null || chunk == null || !region.getCenter().equals(chunk.getPos())) {
            FALLBACK_CHUNKS.incrementAndGet();
            return root;
        }
        try {
            Set<ResourceKey<Biome>> chunkBiomes = collectChunkAndBorderBiomes(region, chunk);
            if (chunkBiomes == null || chunkBiomes.isEmpty()) {
                FALLBACK_CHUNKS.incrementAndGet();
                return root;
            }
            CachedResult result = specializeForBiomesInternal(root, chunkBiomes);
            SPECIALIZED_CHUNKS.incrementAndGet();
            return result.rule;
        } catch (Throwable t) {
            FALLBACK_CHUNKS.incrementAndGet();
            if (LOGGED_WARN_COUNT.incrementAndGet() <= 5) {
                LOGGER.warn("SurfaceRuleNormalizer failed cleanly; keeping original RuleSource", t);
            }
            return root;
        }
    }

    /**
     * Package-private test hook allowing unit tests to specialize a rule tree directly against a
     * fixed set of biomes without constructing a {@link WorldGenRegion}. Bypasses the kill switch
     * on purpose: the production entry point ({@link #specializeForChunk}) is the one the flag
     * gates.
     */
    static SurfaceRules.RuleSource specializeForBiomes(
            SurfaceRules.RuleSource root,
            Set<ResourceKey<Biome>> allowedBiomes
    ) {
        if (root == null) {
            return null;
        }
        if (allowedBiomes == null || allowedBiomes.isEmpty()) {
            return root;
        }
        return specializeForBiomesInternal(root, allowedBiomes).rule;
    }

    static SurfaceRules.RuleSource emptyRule() {
        return RuleAccess.EMPTY_RULE;
    }

    /** Resets the simple telemetry counters (specialized/fallback chunk counts). */
    public static void resetStats() {
        SPECIALIZED_CHUNKS.set(0L);
        FALLBACK_CHUNKS.set(0L);
        LOGGED_FIRST_SPEC.set(0);
    }

    /** One-line telemetry summary for the session log. */
    public static String formatSummary() {
        return "surfaceRuleNormalize specialized=" + SPECIALIZED_CHUNKS.get()
                + ", fallback=" + FALLBACK_CHUNKS.get();
    }

    private static Set<ResourceKey<Biome>> collectChunkAndBorderBiomes(WorldGenRegion region, ChunkAccess chunk) {
        Set<Holder<Biome>> holders = new HashSet<>(8);
        for (LevelChunkSection section : chunk.getSections()) {
            section.getBiomes().getAll(holders::add);
        }

        ChunkPos center = chunk.getPos();
        int cx = center.x;
        int cz = center.z;

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int nx = cx + dx;
                int nz = cz + dz;
                if (!region.hasChunk(nx, nz)) {
                    return null;
                }
                ChunkAccess neighbor = region.getChunk(nx, nz, ChunkStatus.BIOMES, false);
                if (neighbor == null) {
                    return null;
                }

                // Only the 1-quart Voronoi border column of the neighbour can appear in this
                // chunk's columns (the Voronoi cell size is 4 blocks = 1 quart).
                int qxMin = (dx == -1) ? 3 : 0;
                int qxMax = (dx == 1) ? 0 : 3;
                int qzMin = (dz == -1) ? 3 : 0;
                int qzMax = (dz == 1) ? 0 : 3;

                for (LevelChunkSection section : neighbor.getSections()) {
                    PalettedContainerRO<Holder<Biome>> biomes = section.getBiomes();
                    if (!biomes.maybeHas(b -> !holders.contains(b))) {
                        continue;
                    }
                    for (int qy = 0; qy < 4; qy++) {
                        for (int qx = qxMin; qx <= qxMax; qx++) {
                            for (int qz = qzMin; qz <= qzMax; qz++) {
                                holders.add(biomes.get(qx, qy, qz));
                            }
                        }
                    }
                }
            }
        }

        if (holders.isEmpty()) {
            return null;
        }
        Set<ResourceKey<Biome>> keys = new HashSet<>(holders.size() * 2);
        for (Holder<Biome> holder : holders) {
            if (holder == null) {
                return null;
            }
            Optional<ResourceKey<Biome>> optKey = holder.unwrapKey();
            if (optKey.isEmpty()) {
                return null;
            }
            keys.add(optKey.get());
        }
        return Set.copyOf(keys);
    }

    private static CachedResult specializeForBiomesInternal(
            SurfaceRules.RuleSource root,
            Set<ResourceKey<Biome>> allowedBiomes
    ) {
        RootCache cache = getOrCreateRootCache(root);
        Set<ResourceKey<Biome>> key = Set.copyOf(allowedBiomes);
        CachedResult cached = cache.byBiomeSet.get(key);
        if (cached != null) {
            return cached;
        }

        try {
            SurfaceRules.RuleSource spec = specializeRule(root, key, 0);
            if (spec == null) {
                spec = RuleAccess.EMPTY_RULE;
            }
            SurfaceRules.RuleSource existing = cache.canonicalTrees.putIfAbsent(spec, spec);
            SurfaceRules.RuleSource canonical = existing != null ? existing : spec;
            CachedResult created = new CachedResult(canonical, countNodes(canonical));
            if (LOGGED_FIRST_SPEC.compareAndSet(0, 1)) {
                LOGGER.info("SurfaceRuleNormalizer: first specialized sample biomes={}, nodes={}",
                        key.size(), created.nodeCount);
            }
            CachedResult raced = cache.byBiomeSet.putIfAbsent(key, created);
            return raced != null ? raced : created;
        } catch (Throwable t) {
            throw new IllegalStateException("Surface rule specialization failed", t);
        }
    }

    private static RootCache getOrCreateRootCache(SurfaceRules.RuleSource root) {
        RootCache cache;
        synchronized (ROOT_CACHES) {
            cache = ROOT_CACHES.get(root);
            if (cache == null) {
                int origNodes = countNodesSafe(root);
                cache = new RootCache(origNodes);
                ROOT_CACHES.put(root, cache);
            }
        }
        return cache;
    }

    @SuppressWarnings("unchecked")
    private static SurfaceRules.RuleSource specializeRule(
            SurfaceRules.RuleSource rule,
            Set<ResourceKey<Biome>> allowedBiomes,
            int depth
    ) throws Exception {
        if (rule == null) {
            return null;
        }
        if (depth >= MAX_DEPTH) {
            return rule;
        }

        Class<?> cls = rule.getClass();
        if (cls == RuleAccess.BLOCK_CLASS) {
            return rule;
        }

        if (cls == RuleAccess.SEQUENCE_CLASS) {
            List<SurfaceRules.RuleSource> seq = sequenceOf(rule);
            if (seq == null || seq.isEmpty()) {
                return null;
            }
            List<SurfaceRules.RuleSource> out = new ArrayList<>(seq.size());
            for (SurfaceRules.RuleSource child : seq) {
                if (appendSpecialized(specializeRule(child, allowedBiomes, depth + 1), out)) {
                    break;
                }
            }
            return combineSequence(out);
        }

        if (cls == RuleAccess.TEST_CLASS) {
            SurfaceRules.ConditionSource ifTrue = ifTrueOf(rule);
            SurfaceRules.RuleSource thenRun = thenRunOf(rule);

            CondResult condResult = evalCondition(ifTrue, allowedBiomes, 0);
            if (condResult == CondResult.ALWAYS_FALSE) {
                return null;
            }
            if (condResult == CondResult.ALWAYS_TRUE) {
                return specializeRule(thenRun, allowedBiomes, depth + 1);
            }
            SurfaceRules.RuleSource normThen = specializeRule(thenRun, condResult.narrowBiomes, depth + 1);
            if (normThen == null) {
                return null;
            }
            if (condResult.cond == ifTrue && normThen == thenRun) {
                return rule;
            }
            return SurfaceRules.ifTrue(condResult.cond, normThen);
        }

        // Any other vanilla rule source (e.g. Bandlands, stone-depth checks) and any modded
        // wrapper: pass through unchanged. The downstream table treats what it cannot classify
        // as UNKNOWN, exactly as it would without this normalizer.
        return rule;
    }

    @SuppressWarnings("unchecked")
    private static CondResult evalCondition(
            SurfaceRules.ConditionSource cond,
            Set<ResourceKey<Biome>> allowedBiomes,
            int depth
    ) throws Exception {
        if (cond == null || depth >= MAX_DEPTH) {
            return CondResult.reduced(cond, allowedBiomes, false);
        }

        Class<?> cls = cond.getClass();
        if (cls == RuleAccess.BIOME_COND_CLASS) {
            List<ResourceKey<Biome>> condBiomes = biomeKeysOf(cond);
            if (condBiomes == null || condBiomes.isEmpty()) {
                return CondResult.ALWAYS_FALSE;
            }
            List<ResourceKey<Biome>> matched = new ArrayList<>(Math.min(condBiomes.size(), allowedBiomes.size()));
            Set<ResourceKey<Biome>> seen = new HashSet<>(Math.min(condBiomes.size(), allowedBiomes.size()) * 2);
            for (ResourceKey<Biome> key : condBiomes) {
                if (allowedBiomes.contains(key) && seen.add(key)) {
                    matched.add(key);
                }
            }
            if (matched.isEmpty()) {
                return CondResult.ALWAYS_FALSE;
            }
            if (matched.size() == allowedBiomes.size()) {
                return CondResult.ALWAYS_TRUE;
            }
            matched.sort(BIOME_KEY_ORDER);
            SurfaceRules.ConditionSource reducedCond = matched.equals(condBiomes)
                    ? cond
                    : SurfaceRules.isBiome(matched.toArray(ResourceKey[]::new));
            return CondResult.reduced(reducedCond, seen, true);
        }

        if (cls == RuleAccess.NOT_CLASS) {
            SurfaceRules.ConditionSource target = notTargetOf(cond);
            if (target == null) {
                return CondResult.reduced(cond, allowedBiomes, false);
            }
            if (target.getClass() == RuleAccess.NOT_CLASS) {
                SurfaceRules.ConditionSource inner = notTargetOf(target);
                return evalCondition(inner, allowedBiomes, depth + 1);
            }
            CondResult sub = evalCondition(target, allowedBiomes, depth + 1);
            if (sub == CondResult.ALWAYS_FALSE) {
                return CondResult.ALWAYS_TRUE;
            }
            if (sub == CondResult.ALWAYS_TRUE) {
                return CondResult.ALWAYS_FALSE;
            }
            if (sub.isExactBiomeSet) {
                List<ResourceKey<Biome>> complement = new ArrayList<>(allowedBiomes.size());
                for (ResourceKey<Biome> key : allowedBiomes) {
                    if (!sub.narrowBiomes.contains(key)) {
                        complement.add(key);
                    }
                }
                if (complement.isEmpty()) {
                    return CondResult.ALWAYS_FALSE;
                }
                if (complement.size() == allowedBiomes.size()) {
                    return CondResult.ALWAYS_TRUE;
                }
                complement.sort(BIOME_KEY_ORDER);
                return CondResult.reduced(
                        SurfaceRules.isBiome(complement.toArray(ResourceKey[]::new)),
                        Set.copyOf(complement),
                        true);
            }
            SurfaceRules.ConditionSource simplified = sub.cond == target ? cond : SurfaceRules.not(sub.cond);
            return CondResult.reduced(simplified, allowedBiomes, false);
        }

        return CondResult.reduced(cond, allowedBiomes, false);
    }

    /**
     * Appends {@code spec} into {@code out}, flattening vanilla sequences and terminating early
     * if an unconditional {@code BlockRuleSource} is reached. Returns {@code true} if an
     * unconditional {@code BlockRuleSource} was appended.
     */
    @SuppressWarnings("unchecked")
    private static boolean appendSpecialized(
            SurfaceRules.RuleSource spec,
            List<SurfaceRules.RuleSource> out
    ) throws Exception {
        if (spec == null) {
            return false;
        }
        Class<?> cls = spec.getClass();
        if (cls == RuleAccess.SEQUENCE_CLASS) {
            List<SurfaceRules.RuleSource> seq = sequenceOf(spec);
            if (seq != null) {
                for (SurfaceRules.RuleSource child : seq) {
                    if (child == null) {
                        continue;
                    }
                    out.add(child);
                    if (child.getClass() == RuleAccess.BLOCK_CLASS) {
                        return true;
                    }
                }
            }
            return false;
        }
        out.add(spec);
        return cls == RuleAccess.BLOCK_CLASS;
    }

    private static SurfaceRules.RuleSource combineSequence(List<SurfaceRules.RuleSource> out) {
        if (out == null || out.isEmpty()) {
            return null;
        }
        if (out.size() == 1) {
            return out.get(0);
        }
        return SurfaceRules.sequence(out.toArray(SurfaceRules.RuleSource[]::new));
    }

    private static int countNodesSafe(SurfaceRules.RuleSource root) {
        try {
            return countNodes(root);
        } catch (Exception ignored) {
            return 1;
        }
    }

    @SuppressWarnings("unchecked")
    private static int countNodes(SurfaceRules.RuleSource rule) throws Exception {
        if (rule == null) {
            return 0;
        }
        Class<?> cls = rule.getClass();
        if (cls == RuleAccess.SEQUENCE_CLASS) {
            List<SurfaceRules.RuleSource> seq = sequenceOf(rule);
            int total = 1;
            if (seq != null) {
                for (SurfaceRules.RuleSource child : seq) {
                    total += countNodes(child);
                }
            }
            return total;
        }
        if (cls == RuleAccess.TEST_CLASS) {
            SurfaceRules.RuleSource thenRun = thenRunOf(rule);
            return 1 + countNodes(thenRun);
        }
        return 1;
    }

    // ---- Record reads: Mixin accessor first, reflective record-component fallback ----

    @SuppressWarnings("unchecked")
    private static List<SurfaceRules.RuleSource> sequenceOf(SurfaceRules.RuleSource rule) throws Exception {
        if (rule instanceof ISurfaceSequenceSourceAccess access) {
            return access.superchunk$sequence();
        }
        if (RuleAccess.SEQUENCE_ACCESSOR == null) {
            throw new IllegalStateException("SequenceRuleSource accessor unavailable (mixins not applied)");
        }
        return (List<SurfaceRules.RuleSource>) RuleAccess.SEQUENCE_ACCESSOR.invoke(rule);
    }

    private static SurfaceRules.ConditionSource ifTrueOf(SurfaceRules.RuleSource rule) throws Exception {
        if (rule instanceof ISurfaceTestRuleSourceAccess access) {
            return access.superchunk$ifTrue();
        }
        if (RuleAccess.TEST_IF_TRUE_ACCESSOR == null) {
            throw new IllegalStateException("TestRuleSource accessor unavailable (mixins not applied)");
        }
        return (SurfaceRules.ConditionSource) RuleAccess.TEST_IF_TRUE_ACCESSOR.invoke(rule);
    }

    private static SurfaceRules.RuleSource thenRunOf(SurfaceRules.RuleSource rule) throws Exception {
        if (rule instanceof ISurfaceTestRuleSourceAccess access) {
            return access.superchunk$thenRun();
        }
        if (RuleAccess.TEST_THEN_RUN_ACCESSOR == null) {
            throw new IllegalStateException("TestRuleSource accessor unavailable (mixins not applied)");
        }
        return (SurfaceRules.RuleSource) RuleAccess.TEST_THEN_RUN_ACCESSOR.invoke(rule);
    }

    private static SurfaceRules.ConditionSource notTargetOf(SurfaceRules.ConditionSource cond) throws Exception {
        if (cond instanceof ISurfaceNotSourceAccess access) {
            return access.superchunk$target();
        }
        if (RuleAccess.NOT_TARGET_ACCESSOR == null) {
            throw new IllegalStateException("NotConditionSource accessor unavailable (mixins not applied)");
        }
        return (SurfaceRules.ConditionSource) RuleAccess.NOT_TARGET_ACCESSOR.invoke(cond);
    }

    @SuppressWarnings("unchecked")
    private static List<ResourceKey<Biome>> biomeKeysOf(SurfaceRules.ConditionSource cond) throws Exception {
        if (cond instanceof ISurfaceBiomeConditionAccess access) {
            return access.superchunk$biomeKeys();
        }
        if (RuleAccess.BIOME_LIST_FIELD == null) {
            throw new IllegalStateException("BiomeConditionSource biome list unavailable (mixins not applied)");
        }
        return (List<ResourceKey<Biome>>) RuleAccess.BIOME_LIST_FIELD.get(cond);
    }
}
