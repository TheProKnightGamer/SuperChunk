package dev.superchunk.compat;

import net.minecraftforge.fml.loading.LoadingModList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Turns off the ModernFix patches that ModernFix itself turns off for C2ME, and the two worldgen
 * patches that SuperChunk's own worldgen replaces.
 *
 * <p>ModernFix disables a few of its options when the {@code c2me} mod is installed
 * ({@code ModernFixEarlyConfig.disableIfModPresent}): they patch the vanilla chunk pipeline (the
 * full-chunk promotion executor, proto-chunk release, chunk-save NBT handling) that C2ME's chunk
 * system replaces. It checks the mod id only. The C2ME bundled in SuperChunk has none, so with
 * SuperChunk those patches stayed on, against a chunk system their authors keep them off for.
 * ModernFix's other mod checks are left alone: the bundled Lithium copy needs none of them, and its
 * {@code vmp} one is for a VMP module (ingredients) that SuperChunk does not bundle.
 *
 * <p>{@code perf.worldgen_allocation} and {@code perf.optimize_surface_rules} change no block: they
 * save allocations and lookups in {@code NoiseChunk}, {@code MaterialRuleList}, the surface rules and
 * {@code SurfaceSystem}. (Both are on by default in the NeoForge 1.21.1 builds; the Forge 1.20.1
 * builds have only the first, off by default.) SuperChunk answers many blocks without running those
 * methods at all, which saves more, but stands down while another mod's code is in them
 * ({@code BlockFillHooks}, {@code MixinSurfaceSystemFast}). So ModernFix's small savings there cost
 * the noise-fill shortcuts, GPU block ids and the fast surface pass.
 *
 * <p>Mixin constructs each config's plugin in registration order, which SuperChunk cannot choose,
 * but constructs every one of them before any decides which of its mixins apply. So either
 * ModernFix's plugin exists already, and its loaded option gets a mod override (as ModernFix's own
 * check adds), or it does not, and the {@code modernfix.config.<option>} system property it reads
 * when it loads is set instead. An option the user set with that property is left as they set it
 * (SuperChunk's shortcuts then stand down for the two worldgen ones, as for any other mod's code).
 * Kill switch: {@code -Dsuperchunk.compat.modernfix=false}.
 */
public final class ModernFixCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-Compat");
    private static final String PLUGIN = "org.embeddedt.modernfix.core.ModernFixMixinPlugin";
    /** What ModernFix 5.27 disables when c2me is installed. Options this ModernFix build lacks are skipped. */
    private static final String[] C2ME_OPTIONS = {
            "mixin.bugfix.paper_chunk_patches",
            "mixin.perf.nbt_memory_usage",
            "mixin.bugfix.chunk_deadlock",
            "mixin.perf.release_protochunks",
    };
    /** ModernFix's versions of SuperChunk's noise-fill and surface work. */
    private static final String[] WORLDGEN_OPTIONS = {
            "mixin.perf.worldgen_allocation",
            "mixin.perf.optimize_surface_rules",
    };

    private ModernFixCompat() {
    }

    /** Called once from {@code SuperChunkMixinPlugin.onLoad}. Never throws. */
    public static void apply() {
        if (!Boolean.parseBoolean(System.getProperty("superchunk.compat.modernfix", "true"))) {
            return;
        }
        try {
            if (LoadingModList.get().getModFileById("modernfix") == null) {
                return;
            }
            Map<?, ?> loaded = loadedOptions();
            List<String> changed = switchOff(loaded, C2ME_OPTIONS);
            if (!changed.isEmpty()) {
                LOGGER.info("[SuperChunk-Compat] ModernFix: switching off {}, as ModernFix does itself when C2ME is "
                        + "installed (SuperChunk bundles C2ME's chunk system).", String.join(", ", changed));
            }
            changed = switchOff(loaded, WORLDGEN_OPTIONS);
            if (!changed.isEmpty()) {
                LOGGER.info("[SuperChunk-Compat] ModernFix: keeping {} off: SuperChunk's own noise fill and surface "
                        + "building do the same work and more, and would stand down for them.", String.join(", ", changed));
            }
        } catch (Throwable t) {
            LOGGER.warn("[SuperChunk-Compat] Could not turn off the ModernFix options that overlap with SuperChunk; they "
                    + "stay as ModernFix's config sets them.", t);
        }
    }

    /** Turns {@code names} off in ModernFix's option map, or by property while it is not loaded; returns those changed. */
    static List<String> switchOff(Map<?, ?> loaded, String[] names) throws ReflectiveOperationException {
        List<String> changed = new ArrayList<>();
        for (String name : names) {
            String property = "modernfix.config." + name;
            if (System.getProperty(property) != null) {
                continue;
            }
            if (loaded == null) {
                System.setProperty(property, "false");
                changed.add(name);
                continue;
            }
            Object option = loaded.get(name);
            if (option != null) {
                override(option);
                changed.add(name);
            }
        }
        return changed;
    }

    /** {@code option.addModOverride(false, "superchunk")}; the first parameter is a boolean or an Object, by version. */
    private static void override(Object option) throws ReflectiveOperationException {
        for (Method method : option.getClass().getMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (method.getName().equals("addModOverride") && types.length == 2 && types[1] == String.class
                    && (types[0] == boolean.class || types[0].isAssignableFrom(Boolean.class))) {
                method.invoke(option, Boolean.FALSE, "superchunk");
                return;
            }
        }
        throw new NoSuchMethodException(option.getClass().getName() + ".addModOverride");
    }

    /** ModernFix's option map if its mixin plugin has been constructed, else {@code null}. */
    private static Map<?, ?> loadedOptions() throws ReflectiveOperationException {
        Class<?> plugin;
        try {
            plugin = Class.forName(PLUGIN, false, ModernFixCompat.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
        Object instance = plugin.getField("instance").get(null);
        if (instance == null) {
            return null;
        }
        Object config = plugin.getField("config").get(instance);
        return config == null ? null : (Map<?, ?>) config.getClass().getMethod("getOptionMap").invoke(config);
    }
}
