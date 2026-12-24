package dev.superchunk;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Checks that the post-apply scan tells SuperChunk-only classes from ones other mods mixed into. */
public final class MixinTargetScanTest {
    public static void main(String[] args) {
        String a = "test.scan.OnlyOurs", b = "test.scan.Foreign", c = "test.scan.ForeignInvisible";
        MixinTargetScan.record(a.replace('.', '/'), node(merged("dev.superchunk.mixin.MixinX", true), plain()));
        MixinTargetScan.record(b, node(merged("dev.superchunk.mixin.MixinX", true), merged("com.other.mod.MixinY", true)));
        MixinTargetScan.record(c, node(plain(), merged("org.example.MixinZ", false)));
        check(MixinTargetScan.foreignMixin(a) == null, "SuperChunk-only class reported foreign");
        check("com.other.mod.MixinY".equals(MixinTargetScan.foreignMixin(b)), "foreign handler missed");
        check("org.example.MixinZ".equals(MixinTargetScan.foreignMixin(c)), "foreign invisible annotation missed");
        check(MixinTargetScan.foreignMixin("test.scan.NeverScanned") != null, "unscanned class must fail closed");
        check(MixinTargetScan.foreignMixin(a, b) != null && MixinTargetScan.foreignMixin(a) == null, "multi-class check");

        // Read-only accessors do not count; setters do.
        MethodNode getter = foreignNamed("com.create.ponder.BiomeManagerAccessor", "catnip$getZoomSeed", "()J");
        getter.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        getter.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, "test/scan/Acc", "biomeZoomSeed", "J"));
        getter.instructions.add(new InsnNode(Opcodes.LRETURN));
        MethodNode invoker = foreignNamed("com.mod.Invoker", "mod$callSearch", "()Ljava/lang/Object;");
        invoker.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        invoker.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "test/scan/Acc", "search", "()Ljava/lang/Object;"));
        invoker.instructions.add(new InsnNode(Opcodes.ARETURN));
        MixinTargetScan.record("test/scan/Acc", node("test/scan/Acc", getter, invoker, plain()));
        check(MixinTargetScan.foreignMixin("test.scan.Acc") == null, "getter/invoker accessors counted as foreign");
        MethodNode setter = foreignNamed("com.lithostitched.Setter", "lithostitched$setIndex", "(Ljava/lang/Object;)V");
        setter.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        setter.instructions.add(new VarInsnNode(Opcodes.ALOAD, 1));
        setter.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, "test/scan/Set", "index", "Ljava/lang/Object;"));
        setter.instructions.add(new InsnNode(Opcodes.RETURN));
        MixinTargetScan.record("test/scan/Set", node("test/scan/Set", setter));
        check("com.lithostitched.Setter".equals(MixinTargetScan.foreignMixin("test.scan.Set")), "setter accessor missed");

        // Per method: an injector call, an overwrite, a body moved by @WrapMethod, a foreign @WrapMethod.
        String owner = "test/scan/Hooked";
        MethodNode handler = foreignNamed("io.wispforest.owo.mixin.Copenhagen", "handler$zzz000$owo$capture", "()V");
        MethodNode doPlace = new MethodNode(Opcodes.ACC_PUBLIC, "doPlace", "()Z", null, null);
        doPlace.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        doPlace.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, owner, handler.name, handler.desc));
        doPlace.instructions.add(new InsnNode(Opcodes.ICONST_1));
        doPlace.instructions.add(new InsnNode(Opcodes.IRETURN));
        MethodNode overwritten = foreignNamed("com.mod.Overwrite", "getAll", "()V");
        MethodNode moved = new MethodNode(Opcodes.ACC_PRIVATE, "place$mixinextras$wrapped$3", "()V", null, null);
        moved.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        moved.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, owner, handler.name, handler.desc));
        moved.instructions.add(new InsnNode(Opcodes.RETURN));
        MethodNode wrapHandler = foreignNamed("com.mod.Wrap", "wrapMethod$zfc000$mod$wrap",
                "(ILcom/llamalad7/mixinextras/injector/wrapoperation/Operation;)Z");
        MethodNode check = new MethodNode(Opcodes.ACC_PUBLIC, "check", "(I)Z", null, null);
        MethodNode untouched = new MethodNode(Opcodes.ACC_PUBLIC, "untouched", "()V", null, null);
        MixinTargetScan.record(owner, node(owner, handler, doPlace, overwritten, moved, wrapHandler, check, untouched));
        check("io.wispforest.owo.mixin.Copenhagen".equals(MixinTargetScan.foreignHook("test.scan.Hooked#doPlace")), "injector call missed");
        check("com.mod.Overwrite".equals(MixinTargetScan.foreignHook("test.scan.Hooked#getAll")), "overwrite missed");
        check("io.wispforest.owo.mixin.Copenhagen".equals(MixinTargetScan.foreignHook("test.scan.Hooked#place")), "wrapped body not folded");
        check("com.mod.Wrap".equals(MixinTargetScan.foreignHook("test.scan.Hooked#check")), "foreign @WrapMethod missed");
        check(MixinTargetScan.foreignHook("test.scan.Hooked#untouched") == null, "untouched method reported hooked");
        check(MixinTargetScan.foreignHook("test.scan.OnlyOurs#plain") == null, "clean class method reported hooked");
        check(MixinTargetScan.foreignHook("test.scan.NeverScanned#x").startsWith("<"), "unscanned class must fail closed per method");

        // Forge production: methods are recorded under SRG names, callers ask by Mojang name.
        MixinTargetScan.record("net/minecraft/world/level/chunk/PalettedContainer",
                node("net/minecraft/world/level/chunk/PalettedContainer",
                        foreignNamed("com.mod.SrgOverwrite", "m_196879_", "(Ljava/util/function/Consumer;)V"), plain()));
        check("com.mod.SrgOverwrite".equals(MixinTargetScan.foreignHook("net.minecraft.world.level.chunk.PalettedContainer#getAll")),
                "SRG-named hook missed");
        seedCopiers();
        fillMarks();
        System.out.println("MixinTargetScan: clean, foreign (visible and invisible), unscanned, accessor, per-method, seed-copier and fill-mark cases passed");
    }

    /** The Fabric biome API's hooks in NoiseChunk do not count, but only those, only there, and nobody else's. */
    private static void seedCopiers() {
        String noiseChunk = "net/minecraft/world/level/levelgen/NoiseChunk", dotted = noiseChunk.replace('/', '.');
        String fabric = "net.fabricmc.fabric.mixin.biome.ChunkNoiseSamplerMixin";
        MethodNode init = foreignNamed(fabric, "handler$bfa000$fabric_biome_api_v1$init", "()V");
        MethodNode sampler = foreignNamed(fabric, "handler$bfa001$fabric_biome_api_v1$createMultiNoiseSampler", "()V");
        MixinTargetScan.record(noiseChunk, node(noiseChunk, init, sampler, calling(noiseChunk, "<init>", init),
                calling(noiseChunk, "cachedClimateSampler", sampler), plain()));
        check(MixinTargetScan.foreignMixin(dotted) == null, "the Fabric biome API's seed hooks counted for NoiseChunk");
        check(MixinTargetScan.foreignHook(dotted + "#cachedClimateSampler") == null, "the Fabric biome API's seed hook counted for the sampler");

        // another mod next to it is still found, in the class and in the same method
        MethodNode fill = foreignNamed("com.other.mod.NoiseChunkMixin", "handler$abc000$other$fill", "()V");
        MethodNode both = calling(noiseChunk, "<init>", init);
        both.instructions.insertBefore(both.instructions.getLast(), new MethodInsnNode(Opcodes.INVOKEVIRTUAL, noiseChunk, fill.name, fill.desc));
        MixinTargetScan.record(noiseChunk, node(noiseChunk, init, sampler, both, calling(noiseChunk, "cachedClimateSampler", sampler),
                fill, calling(noiseChunk, "getInterpolatedState", fill)));
        check(MixinTargetScan.foreignMixin(dotted).contains("other.mod"), "a fill hook hidden by the Fabric biome API's");
        check(MixinTargetScan.foreignHook(dotted + "#getInterpolatedState").contains("other.mod"), "a fill hook missed per method");
        check(MixinTargetScan.foreignHook(dotted + "#<init>").contains("other.mod"), "another mod's hook in the same method missed");

        // the same mixin doing more than it was read for
        MixinTargetScan.record(noiseChunk, node(noiseChunk, init, calling(noiseChunk, "<init>", init), calling(noiseChunk, "updateForY", init)));
        check(fabric.equals(MixinTargetScan.foreignMixin(dotted)), "a new hook of the Fabric biome API's was let through");
        MixinTargetScan.record(noiseChunk, node(noiseChunk, init, calling(noiseChunk, "<init>", init), foreignNamed(fabric, "getInterpolatedState", "()V")));
        check(fabric.equals(MixinTargetScan.foreignMixin(dotted)), "an @Overwrite of the Fabric biome API's was let through");
        MixinTargetScan.record(noiseChunk, node(noiseChunk, foreignNamed(fabric, "redirect$bfa002$fabric_biome_api_v1$x", "()V")));
        check(fabric.equals(MixinTargetScan.foreignMixin(dotted)), "a redirect of the Fabric biome API's was let through");
        // and in another class
        MixinTargetScan.record("test/scan/Elsewhere", node("test/scan/Elsewhere", init, calling("test/scan/Elsewhere", "<init>", init)));
        check(fabric.equals(MixinTargetScan.foreignMixin("test.scan.Elsewhere")), "the seed copiers were let through outside NoiseChunk");
    }

    /** YUNG's API and Iron's Spells change the fill in marked chunks only: named as such, not as foreign. */
    private static void fillMarks() {
        String noiseChunk = "net/minecraft/world/level/levelgen/NoiseChunk", beardifier = "net/minecraft/world/level/levelgen/Beardifier";
        String dottedChunk = noiseChunk.replace('/', '.'), dottedBeard = beardifier.replace('/', '.');
        String yungs = "com.yungnickyoung.minecraft.yungsapi.mixin.NoiseChunkMixin", yungsBeard = "com.yungnickyoung.minecraft.yungsapi.mixin.BeardifierMixin";
        // names as Mixin merged them in a real game (exported class)
        String irons = "io.redspace.ironsspellbooks.mixin.NoiseChunkMixin", ironsBeard = "io.redspace.ironsspellbooks.mixin.BeardifierMixin";
        MethodNode attach = foreignNamed(yungs, "handler$zbf000$yungsapi$attachNoiseChunkToBeardifier", "()V");
        MethodNode fill = foreignNamed(yungs, "handler$zbf000$yungsapi$dontFillMarkedPositions", "()V");
        MethodNode mask = foreignNamed(yungs, "getOrCreateAquiferOverrideMask", "()V");
        MethodNode lambda = foreignNamed(yungs, "mdbdb017$yungsapi$lambda$yungsapi_dontFillMarkedPositions$0$0", "()V");
        MethodNode nuke = foreignNamed(irons, "handler$zzn000$irons_spellbooks$cancelAquifierGeneration", "()V");
        MethodNode status = foreignNamed(irons, "irons_spellbooks$setAquifierStatus", "()V");
        MethodNode state = calling(noiseChunk, "getInterpolatedState", fill);
        state.instructions.insertBefore(state.instructions.getLast(), new MethodInsnNode(Opcodes.INVOKEVIRTUAL, noiseChunk, nuke.name, nuke.desc));
        MixinTargetScan.record(noiseChunk, node(noiseChunk, attach, fill, mask, lambda, nuke, status, calling(noiseChunk, "<init>", attach), state));
        check(MixinTargetScan.foreignMixin(dottedChunk) == null, "a marked-chunk mixin counted as foreign");
        check(MixinTargetScan.fillMarks(dottedChunk).contains(yungs) && MixinTargetScan.fillMarks(dottedChunk).contains(irons), "a marked-chunk mixin was not named");

        MethodNode density = foreignNamed(yungsBeard, "handler$zbb000$yungsapi$calculateDensity", "()V");
        MethodNode setter = foreignNamed(yungsBeard, "setEnhancedJunctionIterator", "()V");
        MethodNode pieces = foreignNamed(ironsBeard, "handler$zza000$irons_spellbooks$injectCustomTerrainAdaptation", "()V");
        MixinTargetScan.record(beardifier, node(beardifier, density, setter, pieces, calling(beardifier, "compute", density),
                calling(beardifier, "lambda$forStructuresInChunk$2", pieces)));
        check(MixinTargetScan.foreignMixin(dottedBeard) == null, "a marked-chunk beardifier mixin counted as foreign");
        check(MixinTargetScan.foreignHook(dottedBeard + "#compute") == null, "the marked-chunk density hook counted for compute");
        check(MixinTargetScan.fillMarks(dottedBeard).trim().equals(yungsBeard), "only YUNG's API marks the beardifier");

        MethodNode override = foreignNamed("dev.worldgen.lithostitched.mixin.common.BeardifierMixin", "handler$zcc000$lithostitched$overrideTerrainAdaption", "()V");
        MixinTargetScan.record(beardifier, node(beardifier, override, calling(beardifier, "lambda$forStructuresInChunk$2", override)));
        check(MixinTargetScan.foreignMixin(dottedBeard) == null && MixinTargetScan.fillMarks(dottedBeard).isEmpty(), "Lithostitched's piece hook counted");
        MixinTargetScan.record(beardifier, node(beardifier, override, calling(beardifier, "isInKernelRange", override)));
        check(MixinTargetScan.foreignMixin(dottedBeard).contains("lithostitched"), "a new hook of Lithostitched's was let through");

        // versions that do more than was read: foreign again, and no marks to rely on
        System.clearProperty("superchunk.internal.mixinScan." + dottedBeard + "#compute");
        MixinTargetScan.record(beardifier, node(beardifier, density, calling(beardifier, "compute", density), calling(beardifier, "getBuryContribution", density)));
        check(yungsBeard.equals(MixinTargetScan.foreignMixin(dottedBeard)), "a new density hook of YUNG's API's was let through");
        check(yungsBeard.equals(MixinTargetScan.foreignHook(dottedBeard + "#compute")), "a new version's hook was not recorded for compute");
        check(MixinTargetScan.fillMarks(dottedBeard).isEmpty(), "marks kept for a mixin that does more");
        MixinTargetScan.record(noiseChunk, node(noiseChunk, fill, calling(noiseChunk, "getInterpolatedState", fill), foreignNamed(yungs, "updateForY", "()V")));
        check(yungs.equals(MixinTargetScan.foreignMixin(dottedChunk)), "an @Overwrite of YUNG's API's was let through");
        MixinTargetScan.record(noiseChunk, node(noiseChunk, fill, calling(noiseChunk, "getInterpolatedState", fill),
                foreignNamed(yungs, "mdbdb017$yungsapi$lambda$yungsapi_somethingNew$0$0", "()V")));
        check(yungs.equals(MixinTargetScan.foreignMixin(dottedChunk)), "an unknown lambda of YUNG's API's was let through");
        check(MixinTargetScan.fillMarks("test.scan.NeverScanned") == null, "an unscanned class must not read as unmarked");
    }

    private static MethodNode calling(String owner, String name, MethodNode handler) {
        MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, name, "(I)V", null, null);
        method.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, owner, handler.name, handler.desc));
        method.instructions.add(new InsnNode(Opcodes.RETURN));
        return method;
    }

    private static MethodNode foreignNamed(String mixin, String name, String desc) {
        MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, name, desc, null, null);
        AnnotationNode annotation = new AnnotationNode("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;");
        annotation.values = new ArrayList<>(List.of("mixin", mixin, "priority", 1000, "sessionId", "x"));
        method.visibleAnnotations = new ArrayList<>(List.of(annotation));
        return method;
    }

    private static ClassNode node(String name, MethodNode... methods) {
        ClassNode node = node(methods);
        node.name = name;
        return node;
    }

    private static ClassNode node(MethodNode... methods) {
        ClassNode node = new ClassNode();
        node.methods = new ArrayList<>(List.of(methods));
        return node;
    }

    private static MethodNode plain() {
        return new MethodNode(Opcodes.ACC_PUBLIC, "plain", "()V", null, null);
    }

    private static MethodNode merged(String mixin, boolean visible) {
        MethodNode method = new MethodNode(Opcodes.ACC_PRIVATE, "handler$zz0$" + mixin.hashCode(), "()V", null, null);
        AnnotationNode annotation = new AnnotationNode("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;");
        annotation.values = new ArrayList<>(List.of("mixin", mixin, "priority", 1000, "sessionId", "x"));
        if (visible) {
            method.visibleAnnotations = new ArrayList<>(List.of(annotation));
        } else {
            method.invisibleAnnotations = new ArrayList<>(List.of(annotation));
        }
        return method;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
