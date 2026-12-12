package dev.superchunk.compat;

import java.lang.reflect.Method;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Interop with the <b>Fabric biome API</b> ({@code fabric_biome_api_v1}: part of Forgified Fabric
 * API, so in every pack with Sinytra Connector; GitHub #48).
 *
 * <p><b>What it keeps on the sampler.</b> The API stores the level seed on the level's
 * {@code Climate.Sampler} <i>object</i>: a hook at the end of {@code RandomState}'s constructor
 * calls {@code fabric_setSeed(seed)} on the sampler that is in the field at that moment. A hook at
 * the end of every {@code NoiseChunk}'s constructor reads it back with {@code fabric_getSeed()},
 * which unboxes a {@code Long} that is null on a sampler the first hook never saw.
 *
 * <p><b>The gap this closes.</b> Compiling a level's density functions replaces its sampler with a
 * new object. Normally that happens before the API's hook ({@code MixinNoiseConfig} is priority
 * 900, the API 1000), so the new sampler is the one that gets the seed. With Bye?Pregen! installed
 * the compile runs after other mods' hooks ({@code MixinNoiseConfigLate}, priority 1100), the seed
 * stayed on the sampler that was thrown away, and every {@code NoiseChunk} failed with
 * {@code Cannot invoke "java.lang.Long.longValue()" because "this.seed" is null}: no chunk got
 * past structure starts and no world could be created.
 *
 * <p><b>What we do.</b> Whoever replaces the sampler gives the new one the seed, whatever the order
 * of the hooks: {@link #seedSampler} makes the call the API's own hook makes. Without the API on
 * the sampler class it does nothing.
 */
public final class FabricBiomeApiCompat {

    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-Compat");

    /** The interface the API's mixin adds to {@code Climate.Sampler} (same name under Forgified Fabric API). */
    static final String SAMPLER_HOOKS = "net.fabricmc.fabric.impl.biome.MultiNoiseSamplerHooks";

    static final String SET_SEED = "fabric_setSeed";

    /** {@code fabric_setSeed(long)} per sampler class: absent on a class the API has not mixed into. */
    private static final ClassValue<Method> SET_SEED_METHOD = new ClassValue<>() {
        @Override
        protected Method computeValue(Class<?> samplerClass) {
            return findSetSeed(samplerClass);
        }
    };

    private static volatile boolean failureLogged;

    private FabricBiomeApiCompat() {
    }

    /**
     * Gives a sampler that replaced a level's own the level seed, as the Fabric biome API's
     * {@code RandomState} hook did for the one it replaced. Never throws.
     *
     * @return whether the API is on the sampler's class and took the seed
     */
    public static boolean seedSampler(Object sampler, long levelSeed) {
        if (sampler == null) {
            return false;
        }
        try {
            Method setSeed = SET_SEED_METHOD.get(sampler.getClass());
            if (setSeed == null) {
                return false;
            }
            setSeed.invoke(sampler, levelSeed);
            return true;
        } catch (Throwable t) {
            if (!failureLogged) {
                failureLogged = true;
                LOGGER.warn("[SuperChunk-Compat] Could not hand the level seed to the Fabric biome API on the compiled "
                        + "climate sampler. If chunks fail with '\"this.seed\" is null', this is why.", t);
            }
            return false;
        }
    }

    /** The interface's own method, so the call does not depend on how the mixin's copy is named or seen. */
    private static Method findSetSeed(Class<?> samplerClass) {
        for (Class<?> type = samplerClass; type != null; type = type.getSuperclass()) {
            for (Class<?> hooks : type.getInterfaces()) {
                if (SAMPLER_HOOKS.equals(hooks.getName())) {
                    try {
                        return hooks.getMethod(SET_SEED, long.class);
                    } catch (NoSuchMethodException | SecurityException e) {
                        return null;
                    }
                }
            }
        }
        return null;
    }
}
