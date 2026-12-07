package dev.superchunk.worldgen;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.VerticalAnchor;

import java.lang.reflect.Proxy;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Standalone regression checks for {@link SurfaceRuleNormalizer}, adapted from
 * gpu-pregenerator's {@code SurfaceRuleNormalizerTest} (MIT, by James-bb-ALT).
 *
 * <p>SuperChunk tests are standalone {@code main()} programs (no JUnit on the test classpath), so
 * the assertions here are explicit {@link #check} calls. Register as
 * {@code surfaceRuleNormalizerRegressionTest} in {@code build.gradle} to run it under
 * {@code ./gradlew check}.
 *
 * <p>Note: this test runs without mixins applied, so the normalizer reads the vanilla records
 * through its reflective fallback path (see {@code SurfaceRuleNormalizer.RuleAccess}); in the game
 * the Mixin accessors are used instead. Both paths are exercised by these same checks.
 */
public final class SurfaceRuleNormalizerTest {

    private static ResourceKey<Biome> TERRALITH_UNDERGROUND_JUNGLE;
    private static ResourceKey<Biome> TERRALITH_YELLOWSTONE;
    private static ResourceKey<Biome> ALEXSCAVES_TOXIC;

    private static int checks;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        try {
            Bootstrap.bootStrap();
        } catch (Throwable ignored) {
            // Record constructors and biome keys used below do not need a full bootstrap.
        }
        TERRALITH_UNDERGROUND_JUNGLE = ResourceKey.create(
                Registries.BIOME, new ResourceLocation("terralith", "cave/underground_jungle"));
        TERRALITH_YELLOWSTONE = ResourceKey.create(
                Registries.BIOME, new ResourceLocation("terralith", "yellowstone"));
        ALEXSCAVES_TOXIC = ResourceKey.create(
                Registries.BIOME, new ResourceLocation("alexscaves", "toxic_caves"));

        handlesNullAndFallbackSafely();
        specializesTerralithStyleTreeAndPrunesDeepCaveBiomeRules();
        simplifiesNotBiomeAndNarrowsThenBranchAndPrunesAfterUnconditionalBlock();
        canonicalizesEquivalentSpecializedTreesAcrossDifferentBiomes();
        flattensNestedSequencesAndPreservesCustomRuleLeafSafely();

        System.out.println("SurfaceRuleNormalizerTest: " + checks + " checks passed");
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("SurfaceRuleNormalizerTest: " + msg);
        }
    }

    private static void checkSame(Object expected, Object actual, String msg) {
        check(expected == actual, msg + " (expected same instance, got " + actual + ")");
    }

    private static void checkNotSame(Object unexpected, Object actual, String msg) {
        check(unexpected != actual, msg + " (expected different instances)");
    }

    @SuppressWarnings("unchecked")
    private static List<SurfaceRules.RuleSource> extractSequence(SurfaceRules.RuleSource rule) throws Exception {
        RecordComponent[] comps = rule.getClass().getRecordComponents();
        check(comps != null, "sequence rule has record components");
        var accessor = comps[0].getAccessor();
        accessor.setAccessible(true);
        return (List<SurfaceRules.RuleSource>) accessor.invoke(rule);
    }

    private static void collectAllNodes(SurfaceRules.RuleSource rule, List<Object> out) throws Exception {
        if (rule == null) {
            return;
        }
        out.add(rule);
        String name = rule.getClass().getName();
        if (name.endsWith("SurfaceRules$SequenceRuleSource")) {
            for (SurfaceRules.RuleSource child : extractSequence(rule)) {
                collectAllNodes(child, out);
            }
        } else if (name.endsWith("SurfaceRules$TestRuleSource")) {
            RecordComponent[] comps = rule.getClass().getRecordComponents();
            var cAcc = comps[0].getAccessor();
            cAcc.setAccessible(true);
            out.add(cAcc.invoke(rule));
            var tAcc = comps[1].getAccessor();
            tAcc.setAccessible(true);
            collectAllNodes((SurfaceRules.RuleSource) tAcc.invoke(rule), out);
        }
    }

    private static void handlesNullAndFallbackSafely() {
        check(SurfaceRuleNormalizer.specializeForChunk(null, null, null) == null,
                "null root stays null");

        SurfaceRules.RuleSource leaf = SurfaceRules.state(Blocks.STONE.defaultBlockState());
        SurfaceRules.RuleSource fallback = SurfaceRuleNormalizer.specializeForChunk(leaf, null, null);
        checkSame(leaf, fallback, "null region falls back to the original rule");
    }

    private static void specializesTerralithStyleTreeAndPrunesDeepCaveBiomeRules() throws Exception {
        SurfaceRules.RuleSource bedrock = SurfaceRules.ifTrue(
                SurfaceRules.verticalGradient("bedrock_floor", VerticalAnchor.bottom(), VerticalAnchor.aboveBottom(5)),
                SurfaceRules.state(Blocks.BEDROCK.defaultBlockState()));

        SurfaceRules.RuleSource surface = SurfaceRules.ifTrue(
                SurfaceRules.abovePreliminarySurface(),
                SurfaceRules.sequence(
                        SurfaceRules.ifTrue(
                                SurfaceRules.isBiome(TERRALITH_YELLOWSTONE),
                                SurfaceRules.state(Blocks.TUFF.defaultBlockState())),
                        SurfaceRules.ifTrue(
                                SurfaceRules.isBiome(Biomes.DESERT),
                                SurfaceRules.state(Blocks.SAND.defaultBlockState())),
                        SurfaceRules.ifTrue(
                                SurfaceRules.isBiome(Biomes.PLAINS, Biomes.FOREST),
                                SurfaceRules.state(Blocks.GRASS_BLOCK.defaultBlockState()))));

        SurfaceRules.RuleSource caveJungle = SurfaceRules.ifTrue(
                SurfaceRules.not(SurfaceRules.abovePreliminarySurface()),
                SurfaceRules.ifTrue(
                        SurfaceRules.isBiome(TERRALITH_UNDERGROUND_JUNGLE),
                        SurfaceRules.state(Blocks.MUD.defaultBlockState())));

        SurfaceRules.RuleSource deepslate = SurfaceRules.ifTrue(
                SurfaceRules.verticalGradient("deepslate", VerticalAnchor.absolute(0), VerticalAnchor.absolute(8)),
                SurfaceRules.state(Blocks.DEEPSLATE.defaultBlockState()));

        SurfaceRules.RuleSource root = SurfaceRules.sequence(bedrock, surface, caveJungle, deepslate);

        // Plain chunk: must completely drop underground_jungle, yellowstone, desert, and remove redundant isBiome(PLAINS, FOREST)
        SurfaceRules.RuleSource plainsSpec = SurfaceRuleNormalizer.specializeForBiomes(root, Set.of(Biomes.PLAINS));
        List<SurfaceRules.RuleSource> top = extractSequence(plainsSpec);
        check(top.size() == 3, "plains specialization has 3 top-level entries, got " + top.size());
        checkSame(bedrock, top.get(0), "bedrock rule passes through unchanged");
        checkSame(deepslate, top.get(2), "deepslate rule passes through unchanged");

        List<Object> allNodes = new ArrayList<>();
        collectAllNodes(plainsSpec, allNodes);
        check(allNodes.stream().noneMatch(o -> o.toString().contains("underground_jungle")),
                "underground_jungle pruned from plains chunk");
        check(allNodes.stream().noneMatch(o -> o.toString().contains("yellowstone")),
                "yellowstone pruned from plains chunk");
        check(allNodes.stream().noneMatch(o -> o.toString().contains("BiomeCondition")),
                "no biome condition survives in the plains specialization");

        // Mixed cave+surface chunk: must keep underground_jungle rule and its biome guard
        SurfaceRules.RuleSource caveSpec = SurfaceRuleNormalizer.specializeForBiomes(
                root, Set.of(Biomes.PLAINS, TERRALITH_UNDERGROUND_JUNGLE));
        List<SurfaceRules.RuleSource> caveTop = extractSequence(caveSpec);
        check(caveTop.size() == 4, "cave specialization has 4 top-level entries, got " + caveTop.size());
        List<Object> caveNodes = new ArrayList<>();
        collectAllNodes(caveSpec, caveNodes);
        check(caveNodes.stream().anyMatch(o -> o.toString().contains("underground_jungle")),
                "underground_jungle kept for a chunk that has it");
    }

    private static void simplifiesNotBiomeAndNarrowsThenBranchAndPrunesAfterUnconditionalBlock() throws Exception {
        SurfaceRules.RuleSource deadAfterBlock = SurfaceRules.state(Blocks.STONE.defaultBlockState());
        SurfaceRules.RuleSource unreachable = SurfaceRules.state(Blocks.DIRT.defaultBlockState());

        SurfaceRules.RuleSource notPlains = SurfaceRules.ifTrue(
                SurfaceRules.not(SurfaceRules.isBiome(Biomes.PLAINS)),
                SurfaceRules.sequence(
                        SurfaceRules.ifTrue(
                                SurfaceRules.isBiome(Biomes.PLAINS, Biomes.FOREST),
                                deadAfterBlock),
                        unreachable));

        // Only {PLAINS}: not(isBiome(PLAINS)) -> ALWAYS_FALSE -> empty rule
        SurfaceRules.RuleSource onlyPlains = SurfaceRuleNormalizer.specializeForBiomes(notPlains, Set.of(Biomes.PLAINS));
        checkSame(SurfaceRuleNormalizer.emptyRule(), onlyPlains, "only-plains collapses to the empty rule");

        // Only {FOREST}: not(isBiome(PLAINS)) -> ALWAYS_TRUE, inner isBiome(PLAINS, FOREST) -> ALWAYS_TRUE, unreachable pruned
        SurfaceRules.RuleSource onlyForest = SurfaceRuleNormalizer.specializeForBiomes(notPlains, Set.of(Biomes.FOREST));
        checkSame(deadAfterBlock, onlyForest, "only-forest reduces to the unconditional block");

        // {PLAINS, FOREST}: not(isBiome(PLAINS)) narrows to {FOREST}, so inner isBiome(PLAINS, FOREST) becomes ALWAYS_TRUE
        SurfaceRules.RuleSource mixed = SurfaceRuleNormalizer.specializeForBiomes(
                notPlains, Set.of(Biomes.PLAINS, Biomes.FOREST));
        check(mixed.getClass().getName().endsWith("SurfaceRules$TestRuleSource"),
                "mixed biomes keep a test node, got " + mixed.getClass().getName());
        RecordComponent[] comps = mixed.getClass().getRecordComponents();
        var condAcc = comps[0].getAccessor();
        condAcc.setAccessible(true);
        check(SurfaceRules.isBiome(Biomes.FOREST).equals(condAcc.invoke(mixed)),
                "mixed condition narrows to isBiome(FOREST)");
        var thenAcc = comps[1].getAccessor();
        thenAcc.setAccessible(true);
        checkSame(deadAfterBlock, thenAcc.invoke(mixed), "mixed then-branch is the unconditional block");

        // Double negation Not(Not(isBiome(ALEXSCAVES_TOXIC))) on {PLAINS} -> ALWAYS_FALSE -> empty rule
        SurfaceRules.RuleSource dblNot = SurfaceRuleNormalizer.specializeForBiomes(
                SurfaceRules.ifTrue(
                        SurfaceRules.not(SurfaceRules.not(SurfaceRules.isBiome(ALEXSCAVES_TOXIC))),
                        deadAfterBlock),
                Set.of(Biomes.PLAINS));
        checkSame(SurfaceRuleNormalizer.emptyRule(), dblNot, "double negation on an absent biome collapses to the empty rule");
    }

    private static void canonicalizesEquivalentSpecializedTreesAcrossDifferentBiomes() {
        SurfaceRules.RuleSource bedrock = SurfaceRules.state(Blocks.BEDROCK.defaultBlockState());
        SurfaceRules.RuleSource desertOnly = SurfaceRules.ifTrue(
                SurfaceRules.isBiome(Biomes.DESERT),
                SurfaceRules.state(Blocks.SAND.defaultBlockState()));
        SurfaceRules.RuleSource root = SurfaceRules.sequence(desertOnly, bedrock);

        SurfaceRules.RuleSource plainsSpec = SurfaceRuleNormalizer.specializeForBiomes(root, Set.of(Biomes.PLAINS));
        SurfaceRules.RuleSource forestSpec = SurfaceRuleNormalizer.specializeForBiomes(root, Set.of(Biomes.FOREST));
        checkSame(bedrock, plainsSpec, "plains specialization canonicalizes to the bedrock leaf");
        checkSame(plainsSpec, forestSpec, "plains and forest specializations share one canonical tree");

        // Also when composite sequences become identical after pruning
        SurfaceRules.RuleSource shared = SurfaceRules.ifTrue(SurfaceRules.steep(), bedrock);
        SurfaceRules.RuleSource root2 = SurfaceRules.sequence(desertOnly, shared, SurfaceRules.state(Blocks.STONE.defaultBlockState()));
        SurfaceRules.RuleSource specA = SurfaceRuleNormalizer.specializeForBiomes(root2, Set.of(Biomes.PLAINS));
        SurfaceRules.RuleSource specB = SurfaceRuleNormalizer.specializeForBiomes(root2, Set.of(Biomes.FOREST));
        checkNotSame(root2, specA, "composite specialization is a new tree");
        checkSame(specA, specB, "identical pruned composites share one canonical tree");
    }

    private static void flattensNestedSequencesAndPreservesCustomRuleLeafSafely() throws Exception {
        SurfaceRules.RuleSource a = SurfaceRules.state(Blocks.STONE.defaultBlockState());
        SurfaceRules.RuleSource b = SurfaceRules.state(Blocks.DEEPSLATE.defaultBlockState());
        SurfaceRules.RuleSource custom = (SurfaceRules.RuleSource) Proxy.newProxyInstance(
                SurfaceRules.RuleSource.class.getClassLoader(),
                new Class<?>[]{SurfaceRules.RuleSource.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> args != null && args.length == 1 && args[0] == proxy;
                    case "toString" -> "CustomRuleProxy";
                    default -> null;
                }
        );
        SurfaceRules.RuleSource wrapped = SurfaceRules.ifTrue(
                SurfaceRules.abovePreliminarySurface(),
                SurfaceRules.sequence(SurfaceRules.sequence(a, b)));
        SurfaceRules.RuleSource root = SurfaceRules.sequence(wrapped, custom);

        SurfaceRules.RuleSource specialized = SurfaceRuleNormalizer.specializeForBiomes(root, Set.of(Biomes.PLAINS));
        List<SurfaceRules.RuleSource> top = extractSequence(specialized);
        check(top.size() == 2, "flattened specialization has 2 top-level entries, got " + top.size());
        check(top.get(0).getClass().getName().endsWith("SurfaceRules$TestRuleSource"),
                "first entry stays a test node, got " + top.get(0).getClass().getName());
        checkSame(custom, top.get(1), "custom (modded) rule leaf passes through unchanged");
    }
}
