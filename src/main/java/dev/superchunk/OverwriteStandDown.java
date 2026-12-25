package dev.superchunk;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * Leaves out a SuperChunk mixin that replaces a vanilla method, or redirects a call, when another
 * mod hooks the same method or call.
 *
 * <p><b>Why.</b> Mixin refuses an injector whose target method was replaced by a mixin of the same or
 * a higher priority ("cannot inject into ... merged by ... with priority"), before it looks for the
 * injection point, so {@code require = 0} does not help the other mod and the game does not start
 * (Collections of Optimizations, Valkyrien Skies). Only injectors at the method's entry or exits are
 * exempt. Most of the replaced methods here are plain speed-ups from C2ME and Lithium: without the
 * mixin the vanilla method runs, the result is the same, and the other mod's hook applies as its
 * author wrote it.
 *
 * <p><b>How.</b> {@link SuperChunkMixinExtension} calls {@link #run} for every class just before its
 * mixins apply, with the mixins Mixin is about to use. For each SuperChunk mixin that replaces
 * methods, every other mod's mixin for the class is read: an injector that is not at {@code HEAD},
 * {@code RETURN} or {@code TAIL}, or an {@code @Overwrite}, naming one of those methods is a clash.
 * A mixin listed in {@link #GIVES_WAY} is then removed for this class; one in {@link #STAYS} is part
 * of something that cannot be taken apart (the chunk system, the light engine, a threading fix), so
 * it stays and the log names both mods. A class is transformed once, before it is used, so the
 * choice holds for the whole run.
 *
 * <p><b>Redirected calls.</b> Two {@code @Redirect}s cannot share one call, field access or
 * construction: the second is skipped, which stops the game when it is required and loses that
 * mod's change when it is not; a higher-priority redirect silently takes the place of a lower one.
 * A {@code @ModifyArg} on a redirected call fails the same way. So a SuperChunk mixin's redirects
 * and argument changes are claims too ({@link #sites}), and another mod's {@code @Redirect},
 * {@code @ModifyArg(s)} or {@code @ModifyReceiver} on the same site is a clash. (The chaining
 * {@code @WrapOperation} is not used for these: its handler passes the call's arguments to the
 * original as a boxed array, which costs more than several of these redirects save.) Only mixins in
 * {@link #GIVES_WAY} are removed; any other redirect stays and the log names both mods.
 *
 * <p><b>Wildcards.</b> For a selector with a {@code *} Mixin passes over every method another mixin
 * merged, so such a hook never fails on a replaced method: it is only missing there. That matters
 * where the game's method has what the hook looks for, so for these the method's body is read
 * ({@link #reached}). Sable's {@code method = "*"} hook on one call in {@code ChunkMap} is why.
 *
 * <p>Reading is conservative: a selector that cannot be understood counts as naming every method.
 * The cost of a wrong guess is one optimization, never a wrong block.
 *
 * <p>Kill switch: {@code -Dsuperchunk.compat.overwriteStandDown=false}.
 */
public final class OverwriteStandDown {

    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.compat.overwriteStandDown", "true"));

    static final String OURS = "dev.superchunk.";
    private static final String PROPERTY = "superchunk.internal.standDown.";
    private static final String OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;";
    private static final String LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";
    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-Compat");
    private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<Class<?>, Object> REFMAP_GETTERS = new ConcurrentHashMap<>();
    private static final Object NONE = new Object();

    /**
     * Mixins that only make vanilla code faster and add nothing other code relies on: with one left
     * out, the vanilla method (or the vanilla call a redirect took over) runs. Names are relative to {@code dev.superchunk.}; a nested mixin
     * class is covered by its outer class. Each was read for three things before it was listed: no
     * interface other code casts to, no added member another mixin or class uses, and no state shared
     * with a mixin on another class that would be left half set up.
     */
    static final Set<String> GIVES_WAY = Set.of(
            // C2ME: allocation, math and worldgen speed-ups
            "com.ishland.c2me.opts.allocs.mixin.MixinIdentifier",
            "com.ishland.c2me.opts.allocs.mixin.MixinNbtCompound",
            "com.ishland.c2me.opts.allocs.mixin.MixinNbtList",
            "com.ishland.c2me.opts.allocs.mixin.MixinUtil",
            "com.ishland.c2me.opts.allocs.mixin.surfacebuilder.MixinMaterialRuleContext",
            "com.ishland.c2me.opts.allocs.mixin.surfacebuilder.MixinMaterialRulesSequenceBlockStateRule",
            "com.ishland.c2me.opts.allocs.mixin.surfacebuilder.MixinMaterialRulesSequenceMaterialRule",
            "com.ishland.c2me.opts.dfc.mixin.MixinSplineImplementation",
            "com.ishland.c2me.opts.math.mixin.MixinChunkPos",
            "com.ishland.c2me.opts.math.mixin.MixinOctavePerlinNoiseSampler",
            "com.ishland.c2me.opts.math.mixin.MixinPerlinNoiseSampler",
            "com.ishland.c2me.opts.scheduling.mixin.task_scheduling.MixinServerChunkManager",
            "com.ishland.c2me.opts.worldgen.general.mixin.random_instances.MixinAtomicSimpleRandomFactory",
            // Everything that reads these two does so through instanceof (the GPU block decisions,
            // the cell sign skip, the beard tables), so without them those paths use the CPU.
            "com.ishland.c2me.opts.worldgen.vanilla.mixin.aquifer.MixinAquiferSamplerImpl",
            "com.ishland.c2me.opts.worldgen.vanilla.mixin.structure_weight_sampler.MixinBeardifierBury",
            // C2ME: speed-ups made with redirects only
            "com.ishland.c2me.opts.allocs.mixin.MixinNbtCompound1",
            "com.ishland.c2me.opts.allocs.mixin.MixinNbtList1",
            "com.ishland.c2me.opts.allocs.mixin.object_pooling_caching.MixinOreFeature",
            "com.ishland.c2me.opts.math.mixin.MixinChunkNoiseSampler",
            "com.ishland.c2me.opts.worldgen.general.mixin.random_instances.MixinRedirectAtomicSimpleRandom",
            "com.ishland.c2me.opts.worldgen.general.mixin.random_instances.MixinRedirectAtomicSimpleRandomStatic",
            // Noisium
            "io.github.steveplays28.noisium.mixin.ChainedBlockSourceMixin",
            "io.github.steveplays28.noisium.mixin.NoiseChunkGeneratorMixin",
            // SuperChunk's own surface and biome shortcuts that redirect a call
            "mixin.MixinBiomeManagerFiddle",
            "mixin.MixinSurfaceBiomeConditionMemo",
            "mixin.MixinSurfaceColumnMemo",
            "mixin.MixinSurfaceDeepRules",
            "mixin.MixinSurfaceSystemCellBiome",
            // Lithium
            "net.caffeinemc.mods.lithium.mixin.ai.non_poi_block_search.HoglinSpecificSensorMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.non_poi_block_search.PiglinSpecificSensorMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.non_poi_block_search.RemoveBlockGoalMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.pathing.FlyNodeEvaluatorMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.pathing.WalkNodeEvaluatorMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.poi.tasks.LocateHidingPlaceMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.poi.tasks.RaiderEntityAttackHomeGoalMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.raid.Raider$ObtainRaidLeaderBannerGoalMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.raid.RaiderMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.task.run.long_jump_weighted_choice.LongJumpToRandomPosMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.chunk_random.ServerLevelMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.entity_iteration.EntitySectionMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.entity_tracker.ChunkMap$TrackedEntityMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.enum_values.piston_block.PistonBaseBlockMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.enum_values.piston_handler.PistonStructureResolverMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.enum_values.redstone_wire.RedStoneWireBlockMixin",
            "net.caffeinemc.mods.lithium.mixin.chunk.no_locking.LevelChunkSectionMixin",
            "net.caffeinemc.mods.lithium.mixin.chunk.no_validation.SimpleBitStorageMixin",
            "net.caffeinemc.mods.lithium.mixin.chunk.no_validation.ZeroBitStorageMixin",
            "net.caffeinemc.mods.lithium.mixin.collections.brain.BrainMixin",
            "net.caffeinemc.mods.lithium.mixin.collections.fluid_submersion.EntityMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.collisions.intersection.EntityGetterMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.fast_powder_snow_check.LivingEntityMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.replace_entitytype_predicates.ArmorStandMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.replace_entitytype_predicates.GolemRandomStrollInVillageGoalMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.replace_entitytype_predicates.HangingEntityMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.replace_entitytype_predicates.ItemFrameMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.replace_entitytype_predicates.LlamaFollowCaravanGoalMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.sprinting_particles.EntityMixin",
            "net.caffeinemc.mods.lithium.mixin.world.chunk_ticking.spread_ice.BiomeMixin",
            "net.caffeinemc.mods.lithium.mixin.world.combined_heightmap_update.LevelChunkMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.pathing.PathNavigationRegionMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.poi.fast_portals.PoiManagerMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.poi.fast_portals.PortalForcerMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.raid.RaidMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.task.launch.BrainMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.task.memory_change_counting.BehaviorMixin",
            "net.caffeinemc.mods.lithium.mixin.ai.task.replace_streams.GateBehaviorMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.composter.ComposterMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.deep_passengers.EntityMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.explosion_behavior.EntityBasedExplosionDamageCalculatorMixin",
            "net.caffeinemc.mods.lithium.mixin.alloc.nbt.CompoundTagMixin",
            "net.caffeinemc.mods.lithium.mixin.block.flatten_states.FluidStateMixin",
            "net.caffeinemc.mods.lithium.mixin.block.fluid.flow.FlowingFluidMixin",
            "net.caffeinemc.mods.lithium.mixin.chunk.serialization.PalettedContainerMixin",
            "net.caffeinemc.mods.lithium.mixin.collections.entity_ticking.EntityTickListMixin",
            "net.caffeinemc.mods.lithium.mixin.collections.mob_spawning.WeightedRandomListMixin",
            "net.caffeinemc.mods.lithium.mixin.entity.collisions.movement.EntityMixin",
            "net.caffeinemc.mods.lithium.mixin.gen.cached_generator_settings.NoiseBasedChunkGeneratorMixin",
            "net.caffeinemc.mods.lithium.mixin.math.fast_blockpos.BlockPosMixin",
            "net.caffeinemc.mods.lithium.mixin.math.fast_blockpos.DirectionMixin",
            "net.caffeinemc.mods.lithium.mixin.math.fast_util.AABBMixin",
            "net.caffeinemc.mods.lithium.mixin.math.fast_util.AxisCycleDirectionMixin",
            "net.caffeinemc.mods.lithium.mixin.math.fast_util.DirectionMixin",
            "net.caffeinemc.mods.lithium.mixin.math.sine_lut.MthMixin",
            "net.caffeinemc.mods.lithium.mixin.shapes.blockstate_cache.BlockMixin",
            "net.caffeinemc.mods.lithium.mixin.shapes.precompute_shape_arrays.CubePointRangeMixin",
            "net.caffeinemc.mods.lithium.mixin.shapes.precompute_shape_arrays.CubeVoxelShapeMixin",
            "net.caffeinemc.mods.lithium.mixin.shapes.specialized_shapes.ShapesMixin",
            "net.caffeinemc.mods.lithium.mixin.shapes.specialized_shapes.VoxelShapeMixin",
            "net.caffeinemc.mods.lithium.mixin.world.chunk_access.LevelMixin",
            "net.caffeinemc.mods.lithium.mixin.world.inline_block_access.LevelChunkMixin",
            "net.caffeinemc.mods.lithium.mixin.world.inline_block_access.LevelMixin",
            "net.caffeinemc.mods.lithium.mixin.world.raycast.BlockGetterMixin",
            "net.caffeinemc.mods.lithium.mixin.world.temperature_cache.BiomeMixin",
            "net.caffeinemc.mods.lithium.mixin.world.tick_scheduler.LevelChunkTicksMixin");

    /**
     * Mixins with a replaced method that cannot be left out on their own; the reason is the comment.
     * {@code OverwriteStandDownTest} fails for a mixin with an {@code @Overwrite} that is in neither
     * list, so a new one has to be read and placed.
     */
    static final Set<String> STAYS = Set.of(
            // Starlight is the light engine.
            "ca.spottedleaf.starlight.mixin.common.lightengine.LevelLightEngineMixin",
            "ca.spottedleaf.starlight.mixin.common.lightengine.ThreadedLevelLightEngineMixin",
            // The chunk system and what is built on it (chunk sending, saving, tickets, lighting threads).
            "com.ishland.c2me.notickvd.mixin.MixinChunkTicketManager",
            "com.ishland.c2me.notickvd.mixin.MixinServerAccessibleChunkSending",
            "com.ishland.c2me.rewrites.chunk_serializer.mixin.MixinThreadedAnvilChunkStorage",
            "com.ishland.c2me.rewrites.chunksystem.mixin.MixinChunkTicketManagerTicketDistanceLevelPropagator",
            "com.ishland.c2me.rewrites.chunksystem.mixin.MixinServerChunkManager",
            "com.ishland.c2me.rewrites.chunksystem.mixin.MixinThreadedAnvilChunkStorage",
            "com.ishland.c2me.rewrites.chunksystem.mixin.MixinWorldGenerationProgressLogger",
            "com.ishland.c2me.rewrites.chunksystem.mixin.async_serialization.MixinThreadedAnvilChunkStorage",
            "com.ishland.c2me.threading.lighting.mixin.scalablelux.MixinSchedulingUtil",
            // VMP's player lookup (ChunkMap.getPlayers). Since 2026-11-28 the game's own method answers the
            // same, so it could give way. It stays because the one known clash is CBC Neo Warfare's hook
            // in getPlayers, and that mod is not supported by choice (2026-10-27, compatibility.txt).
            "com.ishland.vmp.mixins.playerwatching.MixinThreadedAnvilChunkStorage",
            // Keeps equal splines equal for the density compiler and the GPU kernels' deduplication.
            "com.ishland.c2me.opts.dfc.mixin.MixinSplineEquality",
            // Lithium: other Lithium mixins call what this one adds (the portal search).
            "net.caffeinemc.mods.lithium.mixin.ai.poi.PoiManagerMixin",
            // Lithium: gives the task list the iterator GateBehaviorMixin casts to.
            "net.caffeinemc.mods.lithium.mixin.ai.task.replace_streams.ShufflingListMixin",
            // Lithium: removes the palette's thread check, which chunks read from several threads rely on.
            "net.caffeinemc.mods.lithium.mixin.chunk.no_locking.PalettedContainerMixin",
            // Lithium: the chunk lookup the chunk system's own hooks sit in.
            "net.caffeinemc.mods.lithium.mixin.world.chunk_access.ServerChunkCacheMixin",
            "net.caffeinemc.mods.lithium.neoforge.mixin.chunk_load_tricks.ChunkLoadTricksMixin",
            // Patches to one known version of Distant Horizons' own classes (fingerprint checked).
            "mixin.compat.MixinDhFullDataSourceRemap",
            "mixin.compat.MixinDhOcclusionCuller",
            "mixin.compat.MixinDhRegionFastChunk");

    private OverwriteStandDown() {
    }

    /** True when {@code mixinSimpleName} (a class in {@link #GIVES_WAY}) was left out for some class. */
    public static boolean stoodDown(String mixinSimpleName) {
        return System.getProperty(PROPERTY + mixinSimpleName) != null;
    }

    /** Whether the mixin class (dotted name) may be left out. */
    static boolean givesWay(String mixinClassName) {
        if (!mixinClassName.startsWith(OURS)) {
            return false;
        }
        String name = mixinClassName.substring(OURS.length());
        if (GIVES_WAY.contains(name)) {
            return true;
        }
        // nested mixin classes (Outer$Inner) go with their outer class
        for (int i = name.indexOf('$'); i >= 0; i = name.indexOf('$', i + 1)) {
            if (GIVES_WAY.contains(name.substring(0, i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks the mixins about to apply to {@code target} and removes SuperChunk's replaced-method
     * mixins that clash with another mod's. {@code mixins} is Mixin's own set for the class.
     */
    static void run(ClassNode target, Collection<? extends IMixinInfo> mixins) {
        if (!ENABLED || target == null) {
            return;
        }
        boolean ours = false;
        boolean foreign = false;
        for (IMixinInfo info : mixins) {
            if (info.getClassName().startsWith(OURS)) {
                ours = true;
            } else {
                foreign = true;
            }
        }
        if (!ours || !foreign) {
            return; // nearly every class: nothing is read
        }
        final int flags = ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES;
        List<IMixinInfo> foreignInfos = null;
        List<ClassNode> foreignNodes = null;
        for (Iterator<? extends IMixinInfo> iterator = mixins.iterator(); iterator.hasNext(); ) {
            IMixinInfo info = iterator.next();
            if (!info.getClassName().startsWith(OURS)) {
                continue;
            }
            Set<String> replaced;
            List<Site> claimed;
            try {
                ClassNode mine = info.getClassNode(flags);
                replaced = replaced(mine, target);
                claimed = sites(mine, remapper(info));
            } catch (Throwable t) {
                continue;
            }
            if (replaced.isEmpty() && claimed.isEmpty()) {
                continue;
            }
            if (foreignNodes == null) {
                foreignInfos = new ArrayList<>();
                foreignNodes = new ArrayList<>();
                for (IMixinInfo other : mixins) {
                    if (!other.getClassName().startsWith(OURS)) {
                        try {
                            ClassNode node = other.getClassNode(flags);
                            foreignInfos.add(other);
                            foreignNodes.add(node);
                        } catch (Throwable ignored) {
                            // a mixin that cannot be read is Mixin's to report
                        }
                    }
                }
            }
            for (int i = 0; i < foreignNodes.size(); i++) {
                UnaryOperator<String> theirNames = remapper(foreignInfos.get(i));
                String clash = replaced.isEmpty() ? null : clash(replaced, foreignNodes.get(i), theirNames, target);
                if (clash == null && !claimed.isEmpty()) {
                    clash = siteClash(claimed, sites(foreignNodes.get(i), theirNames));
                }
                if (clash == null) {
                    continue;
                }
                String mine = info.getClassName();
                String theirs = foreignInfos.get(i).getClassName();
                String targetName = target.name.replace('/', '.');
                String simple = mine.substring(mine.lastIndexOf('.') + 1);
                if (givesWay(mine)) {
                    iterator.remove();
                    System.setProperty(PROPERTY + simple, targetName + " <- " + theirs);
                    if (LOGGED.add(mine + '|' + targetName)) {
                        LOGGER.info("[SuperChunk] {} is left out of {}: {} has {}, so the game's own code runs "
                                + "there and that hook applies as written.", simple, targetName, theirs, clash);
                    }
                } else if (LOGGED.add(mine + '|' + targetName)) {
                    LOGGER.warn("[SuperChunk] {} has {} in {}, code SuperChunk also takes over ({}) and cannot hand "
                            + "back. If the game stops with a Mixin error naming dev.superchunk (\"cannot inject into "
                            + "... merged by\", \"@Redirect conflict\", \"Critical injection failure\"), or that mod's "
                            + "change does nothing, this is the cause: please report this line.",
                            theirs, clash, targetName, simple);
                }
                break;
            }
        }
    }

    /**
     * The methods of {@code target} that {@code mixin} replaces, as {@code name + desc}: its
     * {@code @Overwrite}s, and methods without a Mixin annotation that the target also declares
     * (Mixin replaces those too).
     */
    static Set<String> replaced(ClassNode mixin, ClassNode target) {
        Set<String> out = new HashSet<>();
        for (MethodNode method : mixin.methods) {
            if (method.name.startsWith("<")) {
                continue;
            }
            if (has(method, OVERWRITE)) {
                out.add(method.name + method.desc);
            } else if ((method.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_ABSTRACT)) == 0
                    && !hasMixinAnnotation(method) && declares(target, method.name, method.desc)) {
                out.add(method.name + method.desc);
            }
        }
        return out;
    }

    /**
     * What in {@code foreign} cannot share one of the {@code replaced} methods with a replacement
     * (for the log), or null. {@code remap} turns a selector as written into runtime names;
     * {@code target} is the class before any mixin, or null when it is not at hand.
     */
    static String clash(Set<String> replaced, ClassNode foreign, UnaryOperator<String> remap, ClassNode target) {
        for (MethodNode method : foreign.methods) {
            if (method.name.startsWith("<")) {
                continue;
            }
            if (has(method, OVERWRITE)) {
                if (replaced.contains(method.name + method.desc)) {
                    return "an @Overwrite of " + method.name;
                }
                continue;
            }
            boolean annotated = false;
            for (int pass = 0; pass < 2; pass++) {
                List<AnnotationNode> annotations = pass == 0 ? method.visibleAnnotations : method.invisibleAnnotations;
                if (annotations == null) {
                    continue;
                }
                for (AnnotationNode annotation : annotations) {
                    annotated |= isMixinAnnotation(annotation.desc);
                    Object selectors = value(annotation, "method");
                    if (!(selectors instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof String)) {
                        continue;
                    }
                    if (entryOrExitOnly(annotation, method)) {
                        continue;
                    }
                    for (Object selector : list) {
                        String resolved;
                        try {
                            resolved = remap.apply((String) selector);
                        } catch (Throwable t) {
                            resolved = (String) selector;
                        }
                        if (resolved == null) {
                            resolved = (String) selector;
                        }
                        Selector parsed = Selector.of(resolved);
                        String hit = names(resolved, target != null && parsed.understood && parsed.prefix
                                ? reached(replaced, target, annotation, remap) : replaced);
                        if (hit != null) {
                            return "@" + simpleName(annotation.desc) + " in " + hit;
                        }
                    }
                }
            }
            if (!annotated && (method.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_ABSTRACT)) == 0
                    && replaced.contains(method.name + method.desc)) {
                return "its own " + method.name;
            }
        }
        return null;
    }

    /**
     * Those of {@code replaced} whose body in {@code target} has something one of the injector's
     * {@code @At}s can be. Slices and ordinals are not looked at, and an {@code @At} that is not a plain
     * call, field or construction with a plain target counts as being in every method.
     */
    static Set<String> reached(Set<String> replaced, ClassNode target, AnnotationNode injector, UnaryOperator<String> remap) {
        List<AnnotationNode> ats = ats(injector);
        if (ats.isEmpty()) {
            return replaced;
        }
        Set<String> out = new HashSet<>();
        for (String candidate : replaced) {
            MethodNode body = null;
            for (MethodNode method : target.methods) {
                if (candidate.equals(method.name + method.desc)) {
                    body = method;
                    break;
                }
            }
            for (AnnotationNode at : ats) {
                if (body == null || canBeIn(body, at, remap)) {
                    out.add(candidate);
                    break;
                }
            }
        }
        return out;
    }

    private static boolean canBeIn(MethodNode body, AnnotationNode at, UnaryOperator<String> remap) {
        if (!(value(at, "value") instanceof String point) || !(value(at, "target") instanceof String written)
                || value(at, "desc") != null) {
            return true;
        }
        String kind = point.startsWith("INVOKE") ? "INVOKE" : point;
        String member = resolve(remap, written).replace(" ", "");
        if (!kind.equals("INVOKE") && !kind.equals("FIELD") && !kind.equals("NEW")
                || member.isEmpty() || "@/".indexOf(member.charAt(0)) >= 0
                || member.indexOf('*') >= 0 || member.indexOf('+') >= 0 || member.indexOf('{') >= 0) {
            return true;
        }
        for (AbstractInsnNode insn = body.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            String here = switch (kind) {
                case "INVOKE" -> insn instanceof MethodInsnNode call ? call.name + call.desc : null;
                case "FIELD" -> insn instanceof FieldInsnNode field ? field.name + ':' + field.desc : null;
                default -> insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW ? type.desc : null;
            };
            if (here != null && sameMember(kind, member, here)) {
                return true;
            }
        }
        return false;
    }

    /** The injector's {@code at}: one annotation or a list. */
    private static List<AnnotationNode> ats(AnnotationNode injector) {
        List<AnnotationNode> out = new ArrayList<>();
        Object at = value(injector, "at");
        if (at instanceof AnnotationNode node) {
            out.add(node);
        } else if (at instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof AnnotationNode node) {
                    out.add(node);
                }
            }
        }
        return out;
    }

    /**
     * True when the injector only touches a method's entry or exits, which Mixin allows in a replaced
     * method and which mean the same in a replacement: every {@code @At} is {@code HEAD}, or
     * {@code RETURN}/{@code TAIL} without an ordinal, and nothing reads the replacement's local
     * variables. {@code @WrapMethod} wraps whatever the method is.
     */
    static boolean entryOrExitOnly(AnnotationNode injector, MethodNode handler) {
        String kind = simpleName(injector.desc);
        if (kind.equals("WrapMethod")) {
            return true;
        }
        List<AnnotationNode> ats = ats(injector);
        if (ats.isEmpty()) {
            return false; // @ModifyConstant and anything else without an @At
        }
        boolean exits = false;
        for (AnnotationNode node : ats) {
            Object v = value(node, "value");
            if ("HEAD".equals(v)) {
                continue;
            }
            Object ordinal = value(node, "ordinal");
            if (("RETURN".equals(v) || "TAIL".equals(v)) && (!(ordinal instanceof Integer i) || i < 0)) {
                exits = true;
                continue;
            }
            return false;
        }
        if (!exits) {
            return true;
        }
        // At an exit, anything that reads local variables reads the replacement's, not vanilla's.
        if (kind.equals("ModifyVariable")) {
            return false;
        }
        Object locals = value(injector, "locals");
        if (locals instanceof String[] pair && pair.length == 2 && !"NO_CAPTURE".equals(pair[1])) {
            return false;
        }
        for (int pass = 0; pass < 2; pass++) {
            List<AnnotationNode>[] parameters = pass == 0 ? handler.visibleParameterAnnotations : handler.invisibleParameterAnnotations;
            if (parameters == null) {
                continue;
            }
            for (List<AnnotationNode> parameter : parameters) {
                if (parameter == null) {
                    continue;
                }
                for (AnnotationNode annotation : parameter) {
                    if (LOCAL.equals(annotation.desc) && !Boolean.TRUE.equals(value(annotation, "argsOnly"))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * One call, field access or construction that a mixin takes over ({@code redirect}) or changes
     * the arguments of, in the methods {@code selector} names. {@code member} is the {@code @At}
     * target with runtime names, or empty when the annotation gives none.
     */
    record Site(boolean redirect, String annotation, String selector, String kind, String member) {
    }

    /** The {@code @Redirect}, {@code @ModifyArg(s)} and {@code @ModifyReceiver} sites of a mixin. */
    static List<Site> sites(ClassNode mixin, UnaryOperator<String> remap) {
        List<Site> out = new ArrayList<>();
        for (MethodNode method : mixin.methods) {
            for (int pass = 0; pass < 2; pass++) {
                List<AnnotationNode> annotations = pass == 0 ? method.visibleAnnotations : method.invisibleAnnotations;
                if (annotations == null) {
                    continue;
                }
                for (AnnotationNode annotation : annotations) {
                    String kind = simpleName(annotation.desc);
                    boolean redirect = kind.equals("Redirect") || kind.equals("ModifyReceiver");
                    if (!redirect && !kind.equals("ModifyArg") && !kind.equals("ModifyArgs")) {
                        continue;
                    }
                    if (!isMixinAnnotation(annotation.desc) || !(value(annotation, "method") instanceof List<?> selectors)) {
                        continue;
                    }
                    for (AnnotationNode node : ats(annotation)) {
                        Object v = value(node, "value");
                        Object t = value(node, "target");
                        String where = v instanceof String str ? (str.startsWith("INVOKE") ? "INVOKE" : str) : "";
                        String member = t instanceof String str ? resolve(remap, str) : "";
                        for (Object selector : selectors) {
                            if (selector instanceof String str) {
                                out.add(new Site(redirect, kind, resolve(remap, str), where, member));
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * What in {@code theirs} cannot share a site with one of {@code ours} (for the log), or null. Two
     * argument changes can share a call; a redirect shares with nothing that needs the call itself.
     */
    static String siteClash(List<Site> ours, List<Site> theirs) {
        for (Site mine : ours) {
            for (Site other : theirs) {
                if ((mine.redirect() || other.redirect()) && mine.kind().equals(other.kind())
                        && selectorsOverlap(mine.selector(), other.selector())
                        && sameMember(mine.kind(), mine.member(), other.member())) {
                    Selector method = Selector.of(other.selector());
                    return "@" + other.annotation() + " of " + memberName(other.kind(), other.member())
                            + (method.understood && !method.name.isEmpty() ? " in " + method.name : "");
                }
            }
        }
        return null;
    }

    private static String resolve(UnaryOperator<String> remap, String written) {
        try {
            String resolved = remap.apply(written);
            return resolved == null ? written : resolved;
        } catch (Throwable t) {
            return written;
        }
    }

    /** A Mixin method selector, as far as it is understood: see {@link #names}. */
    private static final class Selector {
        boolean understood;
        boolean prefix;
        String name = "";
        String desc;

        static Selector of(String selector) {
            Selector out = new Selector();
            String s = selector.replace(" ", "");
            out.understood = !s.isEmpty() && s.charAt(0) != '@' && s.indexOf('{') < 0 && s.indexOf('+') < 0;
            if (!out.understood) {
                return out;
            }
            String name = s;
            int paren = name.indexOf('(');
            if (paren >= 0) {
                out.desc = name.substring(paren);
                name = name.substring(0, paren);
            }
            int colon = name.indexOf(':');
            if (colon >= 0) {
                name = name.substring(0, colon);
                out.desc = null;
            }
            if (name.startsWith("L") && name.indexOf(';') > 0) {
                name = name.substring(name.indexOf(';') + 1);
            }
            int dot = Math.max(name.lastIndexOf('.'), name.lastIndexOf(':'));
            if (dot >= 0) {
                name = name.substring(dot + 1);
            }
            if (name.indexOf('/') >= 0) {
                out.understood = false; // a regular expression, or an owner in a form not handled above
                return out;
            }
            out.prefix = name.endsWith("*");
            out.name = out.prefix ? name.substring(0, name.length() - 1) : name;
            return out;
        }
    }

    /** Whether two method selectors can name the same method. */
    static boolean selectorsOverlap(String first, String second) {
        Selector a = Selector.of(first);
        Selector b = Selector.of(second);
        if (!a.understood || !b.understood) {
            return true;
        }
        boolean names;
        if (a.prefix && b.prefix) {
            names = a.name.startsWith(b.name) || b.name.startsWith(a.name);
        } else if (a.prefix) {
            names = b.name.startsWith(a.name);
        } else if (b.prefix) {
            names = a.name.startsWith(b.name);
        } else {
            names = a.name.equals(b.name) || a.name.isEmpty() || b.name.isEmpty();
        }
        return names && (a.prefix || b.prefix || a.desc == null || b.desc == null || a.desc.equals(b.desc));
    }

    /**
     * Whether two {@code @At} targets can be the same member. Owners are not compared (one mod may
     * name the declaring class and another a subclass); a target that is missing matches anything.
     */
    static boolean sameMember(String kind, String first, String second) {
        String a = first.replace(" ", "");
        String b = second.replace(" ", "");
        if (a.isEmpty() || b.isEmpty()) {
            return true;
        }
        if (kind.equals("NEW")) {
            return constructed(a).equals(constructed(b));
        }
        String[] x = nameAndDesc(a);
        String[] y = nameAndDesc(b);
        return x[0].equals(y[0]) && (x[1].isEmpty() || y[1].isEmpty() || x[1].equals(y[1]));
    }

    /** {@code name} and {@code (desc)ret} or {@code :desc} of an {@code @At} target; the descriptor may be empty. */
    private static String[] nameAndDesc(String target) {
        String s = target;
        int split = s.indexOf('(');
        if (split < 0) {
            split = s.indexOf(':');
        }
        String desc = split < 0 ? "" : s.substring(split);
        String name = split < 0 ? s : s.substring(0, split);
        if (name.startsWith("L") && name.indexOf(';') > 0) {
            name = name.substring(name.indexOf(';') + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            name = name.substring(dot + 1);
        }
        return new String[]{name, desc};
    }

    /** The class a {@code NEW} target constructs: {@code (args)Lpkg/Type;}, {@code Lpkg/Type;} or {@code pkg/Type}. */
    private static String constructed(String target) {
        String s = target.substring(target.lastIndexOf(')') + 1);
        if (s.startsWith("L") && s.endsWith(";")) {
            s = s.substring(1, s.length() - 1);
        }
        return s.replace('.', '/');
    }

    private static String memberName(String kind, String member) {
        if (member.isEmpty()) {
            return "a " + kind + " target";
        }
        if (kind.equals("NEW")) {
            String type = constructed(member.replace(" ", ""));
            return "new " + type.substring(type.lastIndexOf('/') + 1);
        }
        return nameAndDesc(member.replace(" ", ""))[0];
    }

    /**
     * The first of {@code replaced} a Mixin method selector names, without its descriptor, or null.
     * Understands {@code name}, {@code name(desc)ret}, an owner in front ({@code Lowner;} or
     * {@code owner.}), and a trailing {@code *}; anything else names every method.
     */
    static String names(String selector, Set<String> replaced) {
        String s = selector.replace(" ", "");
        if (s.startsWith("@MixinSquared:") || s.startsWith("@SuperChunk:")) {
            return null; // aims at another mixin's handler method, not at a method of the class
        }
        Selector parsed = Selector.of(s);
        if (!parsed.understood) {
            return replaced.isEmpty() ? null : withoutDesc(replaced.iterator().next());
        }
        for (String candidate : replaced) {
            int paren = candidate.indexOf('(');
            String candidateName = candidate.substring(0, paren);
            boolean nameMatches = parsed.prefix ? candidateName.startsWith(parsed.name)
                    : candidateName.equals(parsed.name) || parsed.name.isEmpty();
            if (nameMatches && (parsed.desc == null || parsed.prefix || parsed.desc.equals(candidate.substring(paren)))) {
                return candidateName;
            }
        }
        return null;
    }

    /** The mixin's own reference map lookup (obfuscated runtimes), or the identity. */
    private static UnaryOperator<String> remapper(IMixinInfo info) {
        try {
            Object config = info.getConfig();
            Object getter = REFMAP_GETTERS.computeIfAbsent(config.getClass(), c -> {
                try {
                    Method m = c.getMethod("getReferenceMapper");
                    m.setAccessible(true);
                    return m;
                } catch (Throwable t) {
                    return NONE;
                }
            });
            if (getter instanceof Method method
                    && method.invoke(config) instanceof org.spongepowered.asm.mixin.refmap.IReferenceMapper mapper) {
                final String owner = info.getClassName().replace('.', '/');
                return selector -> mapper.remap(owner, selector);
            }
        } catch (Throwable ignored) {
            // selectors are compared as written
        }
        return UnaryOperator.identity();
    }

    private static String withoutDesc(String nameAndDesc) {
        int paren = nameAndDesc.indexOf('(');
        return paren < 0 ? nameAndDesc : nameAndDesc.substring(0, paren);
    }

    private static boolean declares(ClassNode node, String name, String desc) {
        for (MethodNode method : node.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return true;
            }
        }
        return false;
    }

    private static boolean has(MethodNode method, String desc) {
        return find(method.visibleAnnotations, desc) || find(method.invisibleAnnotations, desc);
    }

    private static boolean find(List<AnnotationNode> annotations, String desc) {
        if (annotations != null) {
            for (AnnotationNode annotation : annotations) {
                if (annotation.desc.equals(desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasMixinAnnotation(MethodNode method) {
        for (int pass = 0; pass < 2; pass++) {
            List<AnnotationNode> annotations = pass == 0 ? method.visibleAnnotations : method.invisibleAnnotations;
            if (annotations != null) {
                for (AnnotationNode annotation : annotations) {
                    if (isMixinAnnotation(annotation.desc)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isMixinAnnotation(String desc) {
        return desc.startsWith("Lorg/spongepowered/asm/mixin/") || desc.startsWith("Lcom/llamalad7/mixinextras/")
                || desc.startsWith("Lcom/bawnorton/mixinsquared/");
    }

    private static Object value(AnnotationNode annotation, String key) {
        if (annotation.values != null) {
            for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                if (key.equals(annotation.values.get(i))) {
                    return annotation.values.get(i + 1);
                }
            }
        }
        return null;
    }

    private static String simpleName(String desc) {
        int slash = desc.lastIndexOf('/');
        return desc.substring(slash + 1, desc.length() - 1);
    }
}
