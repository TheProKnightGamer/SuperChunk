package dev.superchunk.com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.atomic.AtomicInteger;

@Mixin(StructureStart.class)
public class MixinStructureStart {

    private final AtomicInteger referencesAtomic = new AtomicInteger();

    @Dynamic
    @Redirect(method = "*", at = @At(value = "FIELD", target = "Lnet/minecraft/world/level/levelgen/structure/StructureStart;references:I", opcode = Opcodes.GETFIELD))
    private int redirectGetReferences(StructureStart structureStart) {
        return referencesAtomic.get();
    }

    /**
     * Atomic count (ishland). Upstream replaces {@code addReference}; SuperChunk wraps it instead
     * (2026-11-26), so another mod's hook in the method still applies and runs. The game's own
     * {@code ++this.references} then writes the plain field, which nothing reads: every read of it
     * goes through {@link #redirectGetReferences}.
     */
    @WrapMethod(method = "addReference")
    private void superchunk$countAtomically(Operation<Void> original) {
        this.referencesAtomic.incrementAndGet();
        original.call();
    }
}
