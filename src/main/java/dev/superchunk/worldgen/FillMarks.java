package dev.superchunk.worldgen;

import dev.superchunk.MixinTargetScan;
import dev.superchunk.com.ishland.c2me.base.mixin.access.IChunkNoiseSampler;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ListIterator;
import java.util.concurrent.atomic.LongAdder;

/**
 * Mods whose code in the noise fill does something only in chunks they mark: YUNG's API and Iron's
 * Spells 'n Spellbooks, near their own structures. The fill shortcuts ({@link BlockFillHooks}) and
 * the beardifier replica stay on with them and step aside in the marked chunks.
 *
 * <p>YUNG's API keeps two lists on the {@code Beardifier}, its structure pieces and their junctions
 * near the chunk. For every block, a hook at the end of {@code compute} adds the lists' terms to the
 * density and, where one is not zero, may put the block in a mask; a hook at the end of
 * {@code NoiseChunk.getInterpolatedState} replaces water and lava at masked blocks. With both lists
 * empty the first returns the density it was given and the mask stays empty, so neither changes
 * anything. Iron's Spells puts an object on the {@code NoiseChunk} when a structure it tracks is
 * near, and its {@code getInterpolatedState} hook returns at once without one.
 *
 * <p>The marks are complete before anything asks: the lists are filled before the beardifier reaches
 * the {@code NoiseChunk} constructor, and Iron's Spells sets its object before
 * {@code createNoiseChunk} returns. So the answer is kept per object.
 *
 * <p>{@link MixinTargetScan} names the mixins this holds for, and only while they hook exactly what
 * they were read to hook; otherwise they count like any other mod's. If a mark cannot be read here,
 * every chunk counts as marked. {@code -Dsuperchunk.worldgen.fillMarks=false} has the same effect: with
 * one of these mods, no chunk uses the shortcuts.
 */
public final class FillMarks {

    /** Implemented on {@code NoiseChunk}: this chunk's answer. */
    public interface Cache {
        byte superchunk$fillMark();

        void superchunk$setFillMark(byte mark);
    }

    public static final byte UNKNOWN = 0;
    public static final byte UNMARKED = 1;
    public static final byte MARKED = 2;

    private static final String BEARDIFIER = "net.minecraft.world.level.levelgen.Beardifier";
    private static final String NOISE_CHUNK = "net.minecraft.world.level.levelgen.NoiseChunk";
    private static final String YUNGS_BEARDIFIER = "com.yungnickyoung.minecraft.yungsapi.mixin.BeardifierMixin";
    private static final String YUNGS_NOISE_CHUNK = "com.yungnickyoung.minecraft.yungsapi.mixin.NoiseChunkMixin";
    private static final String IRONS_NOISE_CHUNK = "io.redspace.ironsspellbooks.mixin.NoiseChunkMixin";

    private static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.fillMarks", "true"));

    /** {@code -Dsuperchunk.debug.fillMarks=true}: logs how many chunks were marked. */
    private static final boolean COUNT = Boolean.getBoolean("superchunk.debug.fillMarks");
    private static final LongAdder MARKED_CHUNKS = new LongAdder();
    private static final LongAdder ALL_CHUNKS = new LongAdder();

    private static final Object NEVER = new Object();
    private static final Object ALWAYS = new Object();
    /** {@link #NEVER}, {@link #ALWAYS} or the getters ({@code MethodHandle[]}); null: not looked up. */
    private static volatile Object beardMarks;
    private static volatile Object chunkMarks;

    private FillMarks() {
    }

    /** Whether another mod's code has to run in this chunk's block fill. */
    public static boolean marked(NoiseChunk chunk) {
        Object marks = chunkMarks;
        if (marks == null) {
            marks = lookUpChunk();
        }
        if (marks == NEVER && beardMarks == NEVER) {
            return false; // the usual case: neither mod is installed
        }
        byte mark = chunk instanceof Cache cache ? cache.superchunk$fillMark() : UNKNOWN;
        if (mark == UNKNOWN) {
            boolean marked = read(marks, chunk)
                    || ((IChunkNoiseSampler) chunk).getBeardifier() instanceof Beardifier beardifier && marked(beardifier);
            mark = marked ? MARKED : UNMARKED;
            if (chunk instanceof Cache cache) {
                cache.superchunk$setFillMark(mark);
            }
            if (COUNT) {
                count(marked);
            }
        }
        return mark == MARKED;
    }

    /** Whether another mod's code has to run in this beardifier's {@code compute}. */
    public static boolean marked(Beardifier beardifier) {
        Object marks = beardMarks;
        if (marks == null) {
            marks = lookUpBeardifier();
        }
        return marks != NEVER && read(marks, beardifier);
    }

    private static synchronized Object lookUpBeardifier() {
        if (beardMarks == null) {
            String mixins = MixinTargetScan.fillMarks(BEARDIFIER);
            if (mixins == null) {
                return ALWAYS; // not scanned yet: ask again
            }
            Object marks = NEVER;
            if (mixins.contains(YUNGS_BEARDIFIER)) {
                // the list of pieces is called differently in the 1.20.1 and 1.21.1 versions
                marks = getters(Beardifier.class, new String[][]{
                        {"getEnhancedPieceIterator", "getEnhancedRigidIterator"}, {"getEnhancedJunctionIterator"}});
                log(marks, "YUNG's API");
            }
            beardMarks = marks;
        }
        return beardMarks;
    }

    private static synchronized Object lookUpChunk() {
        if (chunkMarks == null) {
            String mixins = MixinTargetScan.fillMarks(NOISE_CHUNK);
            String beardifier = MixinTargetScan.fillMarks(BEARDIFIER);
            if (mixins == null || beardifier == null) {
                return ALWAYS; // not scanned yet: ask again
            }
            Object marks = NEVER;
            if (mixins.contains(IRONS_NOISE_CHUNK)) {
                marks = getters(NoiseChunk.class, new String[][]{{"irons_spellbooks$getAquifierStatus"}});
                log(marks, "Iron's Spells 'n Spellbooks");
            }
            lookUpBeardifier();
            if (mixins.contains(YUNGS_NOISE_CHUNK) && !beardifier.contains(YUNGS_BEARDIFIER)) {
                marks = ALWAYS; // its mask hook is here, but not the lists that tell which chunks have a mask
                log(marks, "YUNG's API");
            }
            chunkMarks = marks;
        }
        return chunkMarks;
    }

    /** One getter per row, by the first of its names {@code owner} has; {@link #ALWAYS} if a row has none. */
    static Object getters(Class<?> owner, String[][] rows) {
        if (!ENABLED) {
            return ALWAYS;
        }
        MethodHandle[] getters = new MethodHandle[rows.length];
        for (int i = 0; i < rows.length; i++) {
            for (String name : rows[i]) {
                try {
                    getters[i] = MethodHandles.lookup().unreflect(owner.getMethod(name))
                            .asType(MethodType.methodType(Object.class, Object.class));
                    break;
                } catch (ReflectiveOperationException | RuntimeException e) {
                    // not this version's name
                }
            }
            if (getters[i] == null) {
                return ALWAYS;
            }
        }
        return getters;
    }

    /** Whether any getter returns a mark: something other than null and an empty list's iterator. */
    static boolean read(Object marks, Object target) {
        if (!(marks instanceof MethodHandle[] getters)) {
            return marks == ALWAYS;
        }
        try {
            for (MethodHandle getter : getters) {
                Object mark = (Object) getter.invokeExact(target);
                // wherever a list's iterator stands, only an empty list has nothing on either side
                if (mark != null && !(mark instanceof ListIterator<?> list && !list.hasNext() && !list.hasPrevious())) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    private static void log(Object marks, String mod) {
        if (marks == ALWAYS) {
            LoggerFactory.getLogger("SuperChunk-Compat").warn("[SuperChunk] Noise-fill shortcuts are off (GPU block "
                    + "ids, air-cell skip): {}, so its code runs in all of them.", ENABLED
                    ? "could not read which chunks " + mod + " changes" : mod + " is not asked which chunks it changes");
        } else {
            LoggerFactory.getLogger("SuperChunk-Compat").info("[SuperChunk] {} changes the terrain near its own "
                    + "structures: SuperChunk's noise-fill shortcuts step aside in those chunks only.", mod);
        }
    }

    private static void count(boolean marked) {
        ALL_CHUNKS.increment();
        if (marked) {
            MARKED_CHUNKS.increment();
        }
        long all = ALL_CHUNKS.sum();
        if (all % 256 == 0) {
            LoggerFactory.getLogger("SuperChunk-Compat").info("[fill-marks] {} of {} chunks marked", MARKED_CHUNKS.sum(), all);
        }
    }
}
