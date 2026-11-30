package dev.superchunk.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.superchunk.worldgen.BiomeCellLookup;
import dev.superchunk.worldgen.CeilingDepth;
import dev.superchunk.worldgen.DeepSurfacePass;
import dev.superchunk.worldgen.DeepSurfaceRules;
import dev.superchunk.worldgen.ProtoChunkWrites;
import dev.superchunk.worldgen.SurfaceColumn;
import dev.superchunk.worldgen.SurfaceTiming;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * SuperChunk: {@code SurfaceSystem.buildSurface}, statement for statement, on a column held in an array
 * ({@link SurfaceColumn}). Vanilla reads every block of each column through the anonymous {@code BlockColumn}, twice
 * for most (the stone-depth scan reads ahead, then the main loop reads again), and runs the rules for every stone block
 * down to the bottom of the world. Here the reads are array loads, filled a section at a time; below the preliminary
 * surface, a height whose rule answer {@link DeepSurfaceRules} knows takes that answer without {@code updateY} or
 * {@code tryApply}, and a column is walked only as deep as {@link DeepSurfacePass} needs, which does the rest a section at
 * a time. The stone depth below a block is read only as far as {@link CeilingDepth} says the rules can tell apart.
 * Writes, the badlands and frozen-ocean extensions, the rule context and the biome lookups are vanilla's own (with the
 * surface rules' biome getter of {@code MixinSurfaceSystemCellBiome}).
 *
 * <p>The same blocks, writes, heightmap updates, post-processing marks and random draws, in the same order apart from
 * the deep pass's writes, which come after the last column ({@link DeepSurfacePass} says why that changes nothing):
 * {@code -Dsuperchunk.debug.surfaceHash} hashes every chunk's surface for a comparison with the original. Runs for an
 * exact {@code ProtoChunk} without below-zero retrogen whose heightmaps {@link ProtoChunkWrites} can bind, while no
 * other mod's mixin is on {@code SurfaceSystem} or its column, or on the chunk reads it replaces. Kill switch
 * {@code -Dsuperchunk.worldgen.fastSurface=false}.
 */
@Mixin(SurfaceSystem.class)
public abstract class MixinSurfaceSystemFast {

    @Unique
    private static final boolean SUPERCHUNK$ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.fastSurface", "true"));

    @Unique
    private static byte superchunk$hooks;

    @Shadow
    @Final
    private BlockState defaultBlock;

    @Shadow
    private boolean isStone(BlockState state) {
        throw new AssertionError();
    }

    @Shadow
    private void erodedBadlandsExtension(BlockColumn blockColumn, int x, int z, int height, LevelHeightAccessor level) {
        throw new AssertionError();
    }

    @Shadow
    private void frozenOceanExtension(int minSurfaceLevel, Biome biome, BlockColumn blockColumn,
                                      BlockPos.MutableBlockPos topWaterPos, int x, int z, int height) {
        throw new AssertionError();
    }

    // past this many blocks, scan to the run's bottom as vanilla does
    @Unique
    private static final int MAX_LIMIT = 32;

    /** The stone depth below y if the solid run under it ends within {@code limit} blocks, else {@code limit + 1}. */
    @Unique
    private int superchunk$depthBelow(SurfaceColumn column, int y, int limit) {
        for (int d = 1; d <= limit; d++) {
            if (!this.isStone(column.getBlock(y - d))) {
                return d;
            }
        }
        return limit + 1;
    }

    /**
     * {@link #superchunk$depthBelow} for the block under one whose answer was {@code above} (not 1: that block is not
     * solid). The blocks the scan above passed are the ones this one would pass, so only the lowest is read: where the
     * scan above ran out at {@code limit + 1}, the block {@code limit} under this one decides; where it stopped at a
     * block that is not solid, that block is one nearer.
     */
    @Unique
    private int superchunk$depthBelowNext(SurfaceColumn column, int y, int limit, int above) {
        if (above <= limit) {
            return above - 1;
        }
        return this.isStone(column.getBlock(y - limit)) ? limit + 1 : limit;
    }

    /**
     * Whether writing {@code state} over {@code old} does anything. Writing a block over itself changes no palette
     * entry, section counter or heightmap; only a state with a fluid is also marked for post-processing by the write.
     */
    @Unique
    private static boolean superchunk$changes(BlockState old, BlockState state) {
        return state != old || !state.getFluidState().isEmpty();
    }

    @Unique
    private static boolean superchunk$unhooked() {
        byte state = superchunk$hooks;
        if (state == dev.superchunk.worldgen.ForeignHooks.UNKNOWN) {
            String foreign = dev.superchunk.MixinTargetScan.foreignMixin("net.minecraft.world.level.levelgen.SurfaceSystem",
                    "net.minecraft.world.level.levelgen.SurfaceSystem$1");
            state = foreign != null && foreign.startsWith("<") ? dev.superchunk.worldgen.ForeignHooks.UNKNOWN
                    : foreign != null ? dev.superchunk.worldgen.ForeignHooks.HOOKED
                    : dev.superchunk.worldgen.ForeignHooks.state("The surface pass copy (SurfaceSystem.buildSurface)",
                            "net.minecraft.world.level.chunk.ProtoChunk#getBlockState",
                            "net.minecraft.world.level.chunk.ChunkAccess#getSection",
                            "net.minecraft.world.level.chunk.LevelChunkSection#hasOnlyAir");
            if (foreign != null && !foreign.startsWith("<")) {
                org.slf4j.LoggerFactory.getLogger("SuperChunk-Compat").info(
                        "[SuperChunk] The surface pass copy (SurfaceSystem.buildSurface) stands down: {} also changes it.", foreign);
            }
            superchunk$hooks = state;
        }
        return state == dev.superchunk.worldgen.ForeignHooks.CLEAR;
    }

    @WrapMethod(method = "buildSurface", require = 0)
    private void superchunk$fastSurface(RandomState randomState, BiomeManager biomeManager, Registry<Biome> biomes,
                                        boolean useLegacyRandomSource, WorldGenerationContext context, ChunkAccess chunk,
                                        NoiseChunk noiseChunk, SurfaceRules.RuleSource ruleSource, Operation<Void> original) {
        Heightmap[] heightmaps;
        if (!SUPERCHUNK$ENABLED || (SurfaceTiming.off() & SurfaceTiming.FAST_SURFACE) != 0
                || chunk.getClass() != ProtoChunk.class || ((ProtoChunk) chunk).getBelowZeroRetrogen() != null
                || !superchunk$unhooked() || (heightmaps = ProtoChunkWrites.bind((ProtoChunk) chunk)) == null) {
            original.call(randomState, biomeManager, biomes, useLegacyRandomSource, context, chunk, noiseChunk, ruleSource);
            return;
        }
        superchunk$buildSurface(randomState, biomeManager, biomes, useLegacyRandomSource, context, (ProtoChunk) chunk, heightmaps,
                noiseChunk, ruleSource);
    }

    @Unique
    private void superchunk$buildSurface(RandomState randomState, BiomeManager biomeManager, Registry<Biome> biomes,
                                         boolean useLegacyRandomSource, WorldGenerationContext context, ProtoChunk chunk,
                                         Heightmap[] heightmaps, NoiseChunk noiseChunk, SurfaceRules.RuleSource ruleSource) {
        BlockPos.MutableBlockPos blockpos$mutableblockpos = new BlockPos.MutableBlockPos();
        ChunkPos chunkpos = chunk.getPos();
        int i = chunkpos.getMinBlockX();
        int j = chunkpos.getMinBlockZ();
        SurfaceColumn blockcolumn = new SurfaceColumn(chunk, heightmaps, blockpos$mutableblockpos);
        SurfaceRules.Context surfacerules$context = ISurfaceRulesContextAccess.superchunk$create(
                (SurfaceSystem) (Object) this, randomState, chunk, noiseChunk,
                BiomeCellLookup.of(biomeManager, biomeManager::getBiome), biomes, context);
        ISurfaceRulesContextAccess access = (ISurfaceRulesContextAccess) (Object) surfacerules$context;
        SurfaceRules.SurfaceRule surfacerules$surfacerule = ruleSource.apply(surfacerules$context);
        BlockPos.MutableBlockPos blockpos$mutableblockpos1 = new BlockPos.MutableBlockPos();
        DeepSurfaceRules.Table deep = DeepSurfaceRules.ENABLED && (SurfaceTiming.off() & SurfaceTiming.DEEP_RULES) == 0
                ? DeepSurfaceRules.table(ruleSource, context, surfacerules$context) : null;
        CeilingDepth.Limits ceiling = (SurfaceTiming.off() & SurfaceTiming.CEILING_DEPTH) == 0 ? CeilingDepth.of(ruleSource) : null;
        // the rules' answers for blocks past every stone-depth check (the Nether's netherrack, cave dimensions)
        DeepSurfaceRules.Interior interior = DeepSurfaceRules.ENABLED && (SurfaceTiming.off() & SurfaceTiming.DEEP_RULES) == 0
                ? DeepSurfaceRules.interior(ruleSource, context, surfacerules$context, ceiling) : null;
        DeepSurfaceRules.Randoms randoms = deep != null || interior != null ? new DeepSurfaceRules.Randoms(randomState) : null;
        DeepSurfacePass pass = deep != null ? DeepSurfacePass.begin(chunk, heightmaps, deep, this.defaultBlock, randoms) : null;

        for (int k = 0; k < 16; k++) {
            for (int l = 0; l < 16; l++) {
                int i1 = i + k;
                int j1 = j + l;
                int k1 = chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, k, l) + 1;
                blockcolumn.moveTo(i1, j1);
                Holder<Biome> holder = biomeManager.getBiome(blockpos$mutableblockpos1.set(i1, useLegacyRandomSource ? 0 : k1, j1));
                if (holder.is(Biomes.ERODED_BADLANDS)) {
                    this.erodedBadlandsExtension(blockcolumn, i1, j1, k1, chunk);
                }

                int l1 = chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, k, l) + 1;
                access.superchunk$updateXZ(i1, j1);
                // how many blocks under a block the rules can tell apart; past it, the scan to the run's bottom is skipped
                int limit = ceiling != null ? ceiling.limit(access.superchunk$surfaceDepth()) : Integer.MAX_VALUE;
                boolean capped = limit <= MAX_LIMIT;
                // more solid blocks above a block in its run than this, and more than limit under it: no stone-depth check holds
                int floorLimit = interior != null ? interior.floorLimit(access.superchunk$surfaceDepth()) : Integer.MAX_VALUE;
                // the previous stone block's height and its capped depth below, to step the depth down a block at a time
                int depthY = Integer.MIN_VALUE;
                int depthBelow = 0;
                int i2 = 0;
                int j2 = Integer.MIN_VALUE;
                int k2 = Integer.MAX_VALUE;
                int l2 = chunk.getMinBuildHeight();
                // the rules' answer is the table's below this (abovePreliminarySurface() is false there)
                int deepBelow = deep != null ? access.superchunk$getMinSurfaceLevel() : Integer.MIN_VALUE;
                // the pass does the heights below this after the last column
                int walkLow = pass != null ? pass.walkLow(k, l, deepBelow, l2) : l2;

                for (int i3 = l1; i3 >= walkLow; i3--) {
                    BlockState blockstate = blockcolumn.getBlock(i3);
                    if (blockstate.isAir()) {
                        i2 = 0;
                        j2 = Integer.MIN_VALUE;
                    } else if (!blockstate.getFluidState().isEmpty()) {
                        if (j2 == Integer.MIN_VALUE) {
                            j2 = i3 + 1;
                        }
                    } else {
                        if (!capped && k2 >= i3) {
                            k2 = DimensionType.WAY_BELOW_MIN_Y;

                            for (int j3 = i3 - 1; j3 >= l2 - 1; j3--) {
                                BlockState blockstate1 = blockcolumn.getBlock(j3);
                                if (!this.isStone(blockstate1)) {
                                    k2 = j3 + 1;
                                    break;
                                }
                            }
                        }

                        i2++;
                        int k3 = capped ? 0 : i3 - k2 + 1;
                        Object answer = i3 < deepBelow ? deep.at(i3) : DeepSurfaceRules.UNKNOWN;
                        if (answer != DeepSurfaceRules.UNKNOWN) {
                            if (blockstate == this.defaultBlock && answer != DeepSurfaceRules.NONE) {
                                answer = DeepSurfaceRules.resolve(answer, i1, i3, j1, randoms);
                                if (answer != DeepSurfaceRules.NONE) {
                                    blockcolumn.setBlock(i3, (BlockState) answer);
                                }
                            }
                        } else {
                            if (capped) {
                                k3 = depthY == i3 + 1 && depthBelow != 1 && limit >= 1
                                        ? superchunk$depthBelowNext(blockcolumn, i3, limit, depthBelow)
                                        : this.superchunk$depthBelow(blockcolumn, i3, limit);
                                depthY = i3;
                                depthBelow = k3;
                            }
                            Object inner = interior != null && i2 > floorLimit && k3 > limit
                                    ? interior.table().at(i3) : DeepSurfaceRules.UNKNOWN;
                            if (inner != DeepSurfaceRules.UNKNOWN && !DeepSurfaceRules.VERIFY) {
                                if (blockstate == this.defaultBlock && inner != DeepSurfaceRules.NONE) {
                                    inner = DeepSurfaceRules.resolve(inner, i1, i3, j1, randoms);
                                    if (inner != DeepSurfaceRules.NONE && superchunk$changes(blockstate, (BlockState) inner)) {
                                        blockcolumn.setBlock(i3, (BlockState) inner);
                                    }
                                }
                            } else {
                                access.superchunk$updateY(i2, k3, j2, i1, i3, j1);
                                if (blockstate == this.defaultBlock) {
                                    BlockState blockstate2 = surfacerules$surfacerule.tryApply(i1, i3, j1);
                                    if (inner != DeepSurfaceRules.UNKNOWN) {
                                        DeepSurfaceRules.verify(i1, i3, j1, DeepSurfaceRules.resolve(inner, i1, i3, j1, randoms), blockstate2);
                                    }
                                    if (blockstate2 != null && superchunk$changes(blockstate, blockstate2)) {
                                        blockcolumn.setBlock(i3, blockstate2);
                                    }
                                }
                            }
                        }
                    }
                }

                if (holder.is(Biomes.FROZEN_OCEAN) || holder.is(Biomes.DEEP_FROZEN_OCEAN)) {
                    this.frozenOceanExtension(access.superchunk$getMinSurfaceLevel(), holder.value(), blockcolumn,
                            blockpos$mutableblockpos1, i1, j1, k1);
                }
            }
        }

        if (pass != null) {
            pass.run();
        }
    }
}
