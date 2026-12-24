package dev.superchunk;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Records, per target class and per target method, whether a mixin outside SuperChunk changes it.
 *
 * <p>Some optimizations replace a whole vanilla method or the objects it creates. They must
 * stand down when another mod has hooked the same code, or that mod's changes would be
 * skipped. Mixin's {@code ClassInfo.getAppliedMixins()} does not answer this for a target class,
 * and its internals are not opened to other modules, so the check reads the transformed class
 * itself: every method a mixin merges into its target, including {@code @Overwrite}s and injector
 * handlers, carries a {@code @MixinMerged(mixin = ...)} annotation. A no-op probe mixin with the
 * highest priority is applied after all others, and {@code SuperChunkMixinPlugin.postApply}
 * passes the finished class here.
 *
 * <p>Merged methods that only expose existing state — accessor getters and invokers, which many
 * mods add for reading (Create's Ponder and ModernFix both add one to {@code BiomeManager}) — do
 * not count: they change nothing. Setters do count.
 *
 * <p>Per method ({@link #foreignHook}): a method is hooked when a foreign mixin overwrote it, when
 * its body calls a foreign merged method (what {@code @Inject}, {@code @Redirect},
 * {@code @ModifyArg}, {@code @WrapOperation} and the like leave behind), or when a foreign
 * MixinExtras {@code @WrapMethod} handler wraps it (that stage runs after this scan, so it is
 * matched by its handler's name and descriptor instead).
 *
 * <p>The mixins in {@link #KNOWN} were read and do not count, as long as they do only what is listed
 * there.
 *
 * <p>Results are kept in system properties rather than a static field so they are visible
 * whichever class loader loaded the plugin and the game code. Forge coremods and other
 * non-Mixin transformers are not visible to this check.
 */
public final class MixinTargetScan {
    private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
    private static final String PROPERTY = "superchunk.internal.mixinScan.";
    private static final String OURS = "dev.superchunk.";

    private static final String NOISE_CHUNK = "net.minecraft.world.level.levelgen.NoiseChunk";
    private static final String BEARDIFIER = "net.minecraft.world.level.levelgen.Beardifier";

    /**
     * What a mixin that does not count was read to do: the methods its {@code @Inject} handlers are
     * called from, and the methods it adds. A version that hooks or adds anything else counts again.
     * {@code marks}: it does change the noise fill, but only in chunks it marks, which
     * {@link dev.superchunk.worldgen.FillMarks} reads.
     */
    private record Known(Set<String> hooks, Set<String> adds, boolean marks) {
    }

    /**
     * The Fabric biome API's {@code NoiseChunk} mixin and two mods' copies of it. At the end of the
     * constructor they read a seed off the level's climate sampler into a field of their own; when
     * {@code cachedClimateSampler} returns they put it on the new sampler, for their End biomes.
     * Neither the block fill nor the climate values read it. Counting them turned the noise-fill
     * shortcuts and the per-column climate reuse off in every pack with the Fabric API.
     */
    private static final Known SEED_COPIER = new Known(Set.of("<init>", "cachedClimateSampler", "m_224359_"), Set.of(), false);

    /**
     * Iron's Spells and Lithostitched give some structure pieces another terrain adjustment while
     * {@code Beardifier.forStructuresInChunk} collects them. That is input to the beardifier, which
     * SuperChunk reads like any other piece, not code that has to run per block.
     */
    private static final Known PIECE_LIST = new Known(Set.of("lambda$forStructuresInChunk$2", "m_223930_"), Set.of(), false);

    /** By target class, then by mixin. */
    private static final Map<String, Map<String, Known>> KNOWN = Map.of(
            NOISE_CHUNK, Map.of(
                    "net.fabricmc.fabric.mixin.biome.ChunkNoiseSamplerMixin", SEED_COPIER,
                    "net.lyof.phantasm.mixin.ChunkNoiseSamplerMixin", SEED_COPIER,
                    "net.mcreator.endlessbiomes.mixins.ChunkNoiseSamplerMixin", SEED_COPIER,
                    "com.yungnickyoung.minecraft.yungsapi.mixin.NoiseChunkMixin", new Known(
                            Set.of("<init>", "getInterpolatedState", "m_209247_"),
                            Set.of("getOrCreateAquiferOverrideMask", "lambda$yungsapi_dontFillMarkedPositions$0"), true),
                    "io.redspace.ironsspellbooks.mixin.NoiseChunkMixin", new Known(
                            Set.of("<init>", "getInterpolatedState", "m_209247_"),
                            Set.of("irons_spellbooks$getAquifierStatus", "irons_spellbooks$setAquifierStatus"), true)),
            BEARDIFIER, Map.of(
                    "com.yungnickyoung.minecraft.yungsapi.mixin.BeardifierMixin", new Known(
                            Set.of("forStructuresInChunk", "compute", "m_223937_", "m_207386_"),
                            Set.of("getEnhancedPieceIterator", "setEnhancedPieceIterator", "getEnhancedRigidIterator",
                                    "setEnhancedRigidIterator", "getEnhancedJunctionIterator",
                                    "setEnhancedJunctionIterator", "getNoiseChunk", "setNoiseChunk"), true),
                    "io.redspace.ironsspellbooks.mixin.BeardifierMixin", PIECE_LIST,
                    "dev.worldgen.lithostitched.mixin.common.BeardifierMixin", PIECE_LIST));

    private MixinTargetScan() {
    }

    /** Called once per probed class after every mixin has been applied to it. */
    public static void record(String targetClassName, ClassNode target) {
        final String className = targetClassName.replace('/', '.');
        // name+desc of every foreign merged method that can change behaviour -> its mixin
        final Map<String, String> foreign = new HashMap<>();
        for (MethodNode method : target.methods) {
            String mixin = foreignMixin(method.visibleAnnotations);
            if (mixin == null) {
                mixin = foreignMixin(method.invisibleAnnotations);
            }
            if (mixin != null && !exposesOnly(method)) {
                foreign.put(method.name + method.desc, mixin);
            }
        }
        final StringBuilder marks = new StringBuilder();
        KNOWN.getOrDefault(className, Map.of()).forEach((mixin, known) -> {
            if (foreign.containsValue(mixin) && doesOnly(known, target, foreign, mixin)) {
                foreign.values().removeIf(mixin::equals);
                if (known.marks()) {
                    marks.append(mixin).append(' ');
                }
            }
        });
        System.setProperty(PROPERTY + "marks." + className, marks.toString());
        String classForeign = null;
        for (MethodNode method : target.methods) {
            classForeign = foreign.get(method.name + method.desc);
            if (classForeign != null) {
                break;
            }
        }
        System.setProperty(PROPERTY + className, classForeign == null ? "" : classForeign);
        if (foreign.isEmpty()) {
            return;
        }
        for (MethodNode method : target.methods) {
            String hook = foreign.get(method.name + method.desc);
            if (hook == null) {
                hook = firstForeignCall(method, target.name, foreign);
            }
            String name = ownName(method);
            if (hook != null && System.getProperty(PROPERTY + className + "#" + name) == null) {
                System.setProperty(PROPERTY + className + "#" + name, hook);
            }
        }
        // @WrapMethod handlers, keyed by the descriptor they wrap (checked above per method)
        for (Map.Entry<String, String> entry : Map.copyOf(foreign).entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("wrapMethod$")) {
                int desc = key.indexOf('(');
                String wrapped = key.substring(desc).replace(OPERATION + ")", ")");
                for (MethodNode method : target.methods) {
                    if (method.desc.equals(wrapped) && !method.name.contains("$")
                            && System.getProperty(PROPERTY + className + "#" + method.name) == null) {
                        System.setProperty(PROPERTY + className + "#" + method.name, entry.getValue());
                    }
                }
            }
        }
    }

    /** Whether everything {@code mixin} left in the class is what {@code known} says. */
    private static boolean doesOnly(Known known, ClassNode target, Map<String, String> foreign, String mixin) {
        final Map<String, String> own = new HashMap<>(foreign);
        own.values().removeIf(other -> !mixin.equals(other));
        for (MethodNode method : target.methods) {
            if (own.containsKey(method.name + method.desc)) {
                if (!method.name.startsWith("handler$") && !known.adds().contains(addedName(method.name))) {
                    return false; // an @Overwrite, a new method, or another kind of injector
                }
            } else if (firstForeignCall(method, target.name, own) != null && !known.hooks().contains(ownName(method))) {
                return false;
            }
        }
        return true;
    }

    /** A mixin's lambda under the name it had there: Mixin merges it as {@code md<session>$[<mod>$]<name>$<n>}. */
    private static String addedName(String name) {
        int lambda = name.startsWith("md") ? name.indexOf("$lambda$") : -1;
        return lambda > 0 ? name.substring(lambda + 1, name.lastIndexOf('$')) : name;
    }

    /**
     * The method's own name: a MixinExtras {@code @WrapMethod} moves the original body (with every
     * injection) into {@code <name>$mixinextras$wrapped$<n>}.
     */
    private static String ownName(MethodNode method) {
        int wrapped = method.name.indexOf("$mixinextras$wrapped$");
        return wrapped > 0 ? method.name.substring(0, wrapped) : method.name;
    }

    /**
     * {@code null} when the class was scanned and only SuperChunk's mixins (or other mods'
     * read-only accessors) were merged into it; otherwise the first foreign mixin found, or a
     * reason the class was not scanned.
     */
    public static String foreignMixin(String className) {
        String recorded = System.getProperty(PROPERTY + className);
        if (recorded == null) {
            return "<" + className + " was not scanned>";
        }
        return recorded.isEmpty() ? null : recorded;
    }

    /**
     * The mixins in {@code className} that change the noise fill in marked chunks only, separated by
     * spaces: they are not reported as foreign. {@code null} when the class was not scanned yet. See
     * {@link dev.superchunk.worldgen.FillMarks}.
     */
    public static String fillMarks(String className) {
        return System.getProperty(PROPERTY + "marks." + className);
    }

    /** The first foreign mixin among {@code classNames}, or {@code null} if all are clean. */
    public static String foreignMixin(String... classNames) {
        for (String name : classNames) {
            String foreign = foreignMixin(name);
            if (foreign != null) {
                return foreign;
            }
        }
        return null;
    }

    /**
     * The first foreign mixin among those of {@code classNames} that were loaded. For a class the probe applies to,
     * "not scanned" means it was never loaded; the plain {@link #foreignMixin(String...)} stops there instead.
     */
    public static String foreignMixinIfLoaded(String... classNames) {
        for (String name : classNames) {
            String foreign = foreignMixin(name);
            if (foreign != null && !foreign.endsWith(" was not scanned>")) {
                return foreign;
            }
        }
        return null;
    }

    /**
     * For {@code "pkg.Class#method"} names (every overload of the method): {@code null} when each
     * class was scanned and none of the methods is hooked by another mod; otherwise the first
     * foreign mixin found, or a reason the class was not scanned.
     */
    public static String foreignHook(String... classHashMethods) {
        for (String name : classHashMethods) {
            String className = name.substring(0, name.indexOf('#'));
            if (System.getProperty(PROPERTY + className) == null) {
                return "<" + className + " was not scanned>";
            }
            String hook = System.getProperty(PROPERTY + name);
            if (hook == null && SRG_NAMES.containsKey(name)) {
                // one SRG name per overload
                for (String srg : SRG_NAMES.get(name).split(",")) {
                    String srgHook = System.getProperty(PROPERTY + className + "#" + srg);
                    if (srgHook != null && !srgHook.isEmpty()) {
                        hook = srgHook;
                        break;
                    }
                }
            }
            if (hook != null && !hook.isEmpty()) {
                return hook;
            }
        }
        return null;
    }

    /**
     * Forge 1.20.1 runs production with SRG method names ({@code m_196879_}), so the scanned class
     * records methods under those names while callers ask by Mojang name. Every method a caller
     * asks about, mapped from {@code srg_to_official_1.20.1.tsrg} (overloads: comma-separated); a dev run records
     * Mojang names and never needs the fallback. A name missing here would read as unhooked in production.
     */
    private static final Map<String, String> SRG_NAMES = Map.ofEntries(
            Map.entry("net.minecraft.world.level.levelgen.DensityFunctions$EndIslandDensityFunction#getHeightValue", "m_224062_"),
            Map.entry("net.minecraft.world.level.levelgen.synth.SimplexNoise#getValue", "m_75464_,m_75467_"),
            Map.entry("net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator#createFluidPicker", "m_247703_,m_224269_"),
            Map.entry("net.minecraft.world.level.levelgen.Beardifier#getBuryContribution", "m_158083_"),
            Map.entry("net.minecraft.world.level.levelgen.Beardifier#getBeardContribution", "m_223925_"),
            Map.entry("net.minecraft.world.level.levelgen.Beardifier#computeBeardContribution", "m_158091_,m_223921_"),
            Map.entry("net.minecraft.world.level.levelgen.Beardifier#isInKernelRange", "m_223919_"),
            Map.entry("net.minecraft.world.level.chunk.PalettedContainer#getAll", "m_196879_"),
            Map.entry("net.minecraft.world.level.chunk.PalettedContainer#count", "m_63099_"),
            Map.entry("net.minecraft.world.level.levelgen.feature.OreFeature#doPlace", "m_225171_"),
            Map.entry("net.minecraft.world.level.levelgen.feature.OreFeature#place", "m_142674_"),
            Map.entry("net.minecraft.world.level.levelgen.feature.OreFeature#canPlaceOre", "m_225186_"),
            Map.entry("net.minecraft.server.level.WorldGenRegion#getHeight", "m_6924_"),
            Map.entry("net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest#test", "m_213865_"),
            Map.entry("net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest#test", "m_213865_"),
            Map.entry("net.minecraft.world.level.levelgen.structure.templatesystem.BlockStateMatchTest#test", "m_213865_"),
            Map.entry("net.minecraft.world.level.levelgen.structure.templatesystem.AlwaysTrueTest#test", "m_213865_"),
            Map.entry("net.minecraft.world.level.chunk.ChunkAccess#getHeight", "m_5885_"),
            Map.entry("net.minecraft.world.level.chunk.ChunkAccess#hasPrimedHeightmap", "m_187658_"),
            Map.entry("net.minecraft.world.level.chunk.ChunkAccess#getOrCreateHeightmapUnprimed", "m_6005_"),
            Map.entry("net.minecraft.world.level.chunk.ProtoChunk#getHeight", "m_5885_"),
            Map.entry("net.minecraft.world.level.levelgen.Heightmap#getFirstAvailable", "m_64242_"),
            Map.entry("net.minecraft.world.level.levelgen.Heightmap#getRawData", "m_64239_"),
            Map.entry("net.minecraft.world.level.chunk.ProtoChunk#getBlockState", "m_8055_"),
            Map.entry("net.minecraft.world.level.chunk.LevelChunk#getBlockState", "m_8055_"),
            Map.entry("net.minecraft.world.level.chunk.ImposterProtoChunk#getBlockState", "m_8055_"),
            Map.entry("net.minecraft.world.level.chunk.ChunkAccess#getSection", "m_183278_"),
            Map.entry("net.minecraft.world.level.chunk.LevelChunkSection#hasOnlyAir", "m_188008_"),
            Map.entry("net.minecraft.world.level.levelgen.SurfaceRules$Context#updateY", "m_189576_"),
            Map.entry("net.minecraft.world.level.levelgen.SurfaceRules$Context#getMinSurfaceLevel", "m_189583_"),
            Map.entry("net.minecraft.world.level.levelgen.SurfaceSystem#buildSurface", "m_224648_"),
            Map.entry("net.minecraft.core.Holder$Reference#is", "m_203425_"),
            Map.entry("net.minecraft.world.level.levelgen.Heightmap#primeHeightmaps", "m_64256_"),
            Map.entry("net.minecraft.world.level.levelgen.XoroshiroRandomSource#setSeed", "m_188584_"),
            Map.entry("net.minecraft.world.level.levelgen.placement.PlacedFeature#placeWithContext", "m_226368_"),
            Map.entry("net.minecraft.world.level.levelgen.placement.PlacementFilter#getPositions", "m_213676_"),
            Map.entry("net.minecraft.world.level.levelgen.placement.RepeatingPlacement#getPositions", "m_213676_"),
            Map.entry("net.minecraft.world.level.levelgen.placement.InSquarePlacement#getPositions", "m_213676_"),
            Map.entry("net.minecraft.world.level.levelgen.placement.HeightmapPlacement#getPositions", "m_213676_"),
            Map.entry("net.minecraft.world.level.levelgen.placement.HeightRangePlacement#getPositions", "m_213676_"),
            Map.entry("net.minecraft.world.level.levelgen.placement.RandomOffsetPlacement#getPositions", "m_213676_"),
            Map.entry("net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer#computeFluid", "m_188447_"),
            Map.entry("net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer#computeFluidType", "m_223903_"),
            Map.entry("net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer#computeSurfaceLevel", "m_223909_"),
            Map.entry("net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer#computeRandomizedFluidSurfaceLevel", "m_223898_"),
            Map.entry("net.minecraft.world.level.levelgen.NoiseChunk#preliminarySurfaceLevel", "m_198256_"),
            Map.entry("net.minecraft.world.level.levelgen.NoiseChunk#computePreliminarySurfaceLevel", "m_198249_"),
            Map.entry("net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator#doFill", "m_224284_"),
            Map.entry("net.minecraft.world.level.levelgen.Beardifier#compute", "m_207386_"),
            Map.entry("net.minecraft.world.level.levelgen.SurfaceRules$VerticalGradientConditionSource$1VerticalGradientCondition#compute", "m_183479_"),
            Map.entry("net.minecraft.world.level.levelgen.structure.pools.JigsawPlacement$Placer#tryPlacingChildren", "m_227264_"),
            Map.entry("net.minecraft.util.ClassInstanceMultiMap#find", "m_13533_"),
            Map.entry("net.minecraft.world.level.biome.Climate$Sampler#sample", "m_183445_"),
            Map.entry("net.minecraft.world.level.levelgen.NoiseChunk#cachedClimateSampler", "m_224359_"),
            Map.entry("net.minecraft.world.level.chunk.ProtoChunk#setBlockState", "m_6978_"),
            Map.entry("net.minecraft.world.level.levelgen.FlatLevelSource#fillFromNoise", "m_213974_"),
            Map.entry("net.minecraft.world.level.levelgen.Heightmap#update", "m_64249_"),
            Map.entry("net.minecraft.world.level.chunk.LevelChunkSection#setBlockState", "m_62986_,m_62991_"),
            Map.entry("net.minecraft.world.level.chunk.PalettedContainer#getAndSet", "m_63091_,m_63096_"),
            Map.entry("net.minecraft.world.level.chunk.PalettedContainer#getAndSetUnchecked", "m_63127_"),
            Map.entry("net.minecraft.world.level.chunk.PalettedContainer#set", "m_156470_,m_63132_"),
            Map.entry("net.minecraft.world.level.chunk.PalettedContainer#pack", "m_188064_"),
            Map.entry("net.minecraft.world.level.chunk.HashMapPalette#idFor", "m_6796_"),
            Map.entry("net.minecraft.world.level.chunk.HashMapPalette#getEntries", "m_187917_"));

    /** A getter ({@code [aload] getfield|getstatic; return}) or invoker ({@code loads; invoke; return}). */
    static boolean exposesOnly(MethodNode method) {
        boolean access = false;
        boolean returned = false;
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            int op = insn.getOpcode();
            if (op < 0) {
                continue; // label, line number, frame
            }
            if (returned) {
                return false;
            }
            if (op >= Opcodes.ILOAD && op <= Opcodes.ALOAD) {
                continue;
            }
            if (!access && (op == Opcodes.GETFIELD || op == Opcodes.GETSTATIC || insn instanceof MethodInsnNode)) {
                access = true;
                continue;
            }
            if (access && op == Opcodes.CHECKCAST) {
                continue;
            }
            if (access && op >= Opcodes.IRETURN && op <= Opcodes.RETURN) {
                returned = true;
                continue;
            }
            return false;
        }
        return access && returned;
    }

    private static String firstForeignCall(MethodNode method, String owner, Map<String, String> foreign) {
        for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(owner)) {
                String hook = foreign.get(call.name + call.desc);
                if (hook != null) {
                    return hook;
                }
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                for (Object arg : indy.bsmArgs) {
                    if (arg instanceof Handle handle && handle.getOwner().equals(owner)) {
                        String hook = foreign.get(handle.getName() + handle.getDesc());
                        if (hook != null) {
                            return hook;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String foreignMixin(List<AnnotationNode> annotations) {
        if (annotations == null) {
            return null;
        }
        for (AnnotationNode annotation : annotations) {
            if (!MERGED.equals(annotation.desc) || annotation.values == null) {
                continue;
            }
            for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                if ("mixin".equals(annotation.values.get(i))) {
                    String mixin = String.valueOf(annotation.values.get(i + 1));
                    if (!mixin.startsWith(OURS)) {
                        return mixin;
                    }
                }
            }
        }
        return null;
    }
}
