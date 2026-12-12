package dev.superchunk.compat;

import java.io.InputStream;
import net.fabricmc.fabric.impl.biome.MultiNoiseSamplerHooks;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * The Fabric biome API keeps the level seed on the level's {@code Climate.Sampler} object, and the
 * density function compile replaces that object. When the compile ran after the API's constructor
 * hook (Bye?Pregen! installed: the late compile), the new sampler had no seed and every
 * {@code NoiseChunk} threw on it: no world could be created (GitHub #48).
 * <ul>
 *   <li>{@link FabricBiomeApiCompat#seedSampler} hands a sampler the seed through the API's own
 *       interface, and leaves objects without it alone;</li>
 *   <li>the compile calls it after it has stored the new sampler, on both paths, with the
 *       constructor's seed.</li>
 * </ul>
 */
public final class FabricBiomeSeedTest {

    public static void main(String[] args) throws Exception {
        seedReachesTheNewSampler();
        objectsWithoutTheApiAreLeftAlone();
        compileSeedsTheSamplerItStored();
        bothPathsPassTheConstructorSeed();
        System.out.println("FabricBiomeSeedTest: PASS");
    }

    /** What the API's mixin makes of a sampler: a boxed seed, null until its hook has run. */
    private static class ApiSampler implements MultiNoiseSamplerHooks {
        private Long seed = null;

        @Override
        public void fabric_setSeed(long seed) {
            this.seed = seed;
        }

        @Override
        public long fabric_getSeed() {
            return this.seed;
        }
    }

    private static final class ApiSamplerSubclass extends ApiSampler {
    }

    private static void seedReachesTheNewSampler() {
        // The bug as reported: a sampler the API's hook never saw throws when a NoiseChunk asks.
        ApiSampler replaced = new ApiSampler();
        boolean threw = false;
        try {
            replaced.fabric_getSeed();
        } catch (NullPointerException expected) {
            threw = true;
        }
        require(threw, "the stand-in does not fail the way the API does");

        for (long seed : new long[] {0L, 1L, -1L, -1778881104763509087L, Long.MIN_VALUE, Long.MAX_VALUE}) {
            ApiSampler sampler = new ApiSampler();
            require(FabricBiomeApiCompat.seedSampler(sampler, seed), "the seed was not handed over");
            require(sampler.fabric_getSeed() == seed, "seed " + seed + " read back as " + sampler.fabric_getSeed());
        }
        ApiSamplerSubclass inherited = new ApiSamplerSubclass();
        require(FabricBiomeApiCompat.seedSampler(inherited, 7L) && inherited.fabric_getSeed() == 7L,
                "the interface is not found on a superclass");
    }

    private static void objectsWithoutTheApiAreLeftAlone() {
        require(!FabricBiomeApiCompat.seedSampler(new Object(), 1L), "an object without the API took a seed");
        require(!FabricBiomeApiCompat.seedSampler("sampler", 1L), "an object without the API took a seed");
        require(!FabricBiomeApiCompat.seedSampler(null, 1L), "null took a seed");
        require(FabricBiomeApiCompat.SAMPLER_HOOKS.equals(MultiNoiseSamplerHooks.class.getName()), "the interface name changed");
    }

    /** In the compile: the call follows the store of the new sampler and passes that field and the seed. */
    private static void compileSeedsTheSamplerItStored() throws Exception {
        MethodNode compile = method("MixinNoiseConfig", "superchunk$compileRouter", "(J)V");
        int store = -1;
        int call = -1;
        int index = 0;
        for (AbstractInsnNode insn = compile.instructions.getFirst(); insn != null; insn = insn.getNext(), index++) {
            if (insn.getOpcode() == Opcodes.PUTFIELD && ((FieldInsnNode) insn).name.equals("sampler")) {
                store = index;
            }
            if (insn instanceof MethodInsnNode invoke && invoke.name.equals("seedSampler")
                    && invoke.owner.equals("dev/superchunk/compat/FabricBiomeApiCompat")) {
                require(call < 0, "the sampler is seeded twice");
                call = index;
                // Arguments: this.sampler (read back from the field), then the seed parameter (slot 1).
                AbstractInsnNode seedLoad = previousReal(insn);
                AbstractInsnNode samplerLoad = previousReal(seedLoad);
                require(seedLoad.getOpcode() == Opcodes.LLOAD && ((org.objectweb.asm.tree.VarInsnNode) seedLoad).var == 1,
                        "the compile does not pass its seed parameter");
                require(samplerLoad.getOpcode() == Opcodes.GETFIELD && ((FieldInsnNode) samplerLoad).name.equals("sampler"),
                        "the compile does not pass the sampler field");
            }
        }
        require(store >= 0, "the compile no longer stores a sampler");
        require(call > store, "the new sampler is not seeded after it is stored (store " + store + ", call " + call + ")");
    }

    /** The early and the late hook both take the constructor's seed (third argument) and pass it on. */
    private static void bothPathsPassTheConstructorSeed() throws Exception {
        String hook = "(Lnet/minecraft/world/level/levelgen/NoiseGeneratorSettings;Lnet/minecraft/core/HolderGetter;J"
                + "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";
        for (String[] path : new String[][] {{"MixinNoiseConfig", "postCreate"}, {"MixinNoiseConfigLate", "superchunk$compileAfterByePregen"}}) {
            MethodNode method = method(path[0], path[1], hook);
            boolean passes = false;
            for (AbstractInsnNode insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof MethodInsnNode invoke && invoke.name.equals("superchunk$compileRouter")) {
                    require(invoke.desc.equals("(J)V"), path[0] + " compiles without a seed");
                    AbstractInsnNode seedLoad = previousReal(insn);
                    // Slots: this 0, settings 1, noises 2, seed 3-4.
                    require(seedLoad.getOpcode() == Opcodes.LLOAD && ((org.objectweb.asm.tree.VarInsnNode) seedLoad).var == 3,
                            path[0] + " does not pass the constructor's seed");
                    passes = true;
                }
            }
            require(passes, path[0] + "." + path[1] + " does not compile the router");
        }
    }

    private static AbstractInsnNode previousReal(AbstractInsnNode insn) {
        AbstractInsnNode previous = insn.getPrevious();
        while (previous != null && previous.getOpcode() < 0) {
            previous = previous.getPrevious();
        }
        require(previous != null, "no instruction before the call");
        return previous;
    }

    private static MethodNode method(String mixin, String name, String desc) throws Exception {
        ClassNode node = new ClassNode();
        String path = "/dev/superchunk/com/ishland/c2me/opts/dfc/mixin/" + mixin + ".class";
        try (InputStream in = FabricBiomeSeedTest.class.getResourceAsStream(path)) {
            require(in != null, mixin + ".class not found");
            new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        for (MethodNode method : node.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return method;
            }
        }
        throw new AssertionError(mixin + "." + name + desc + " not found");
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
