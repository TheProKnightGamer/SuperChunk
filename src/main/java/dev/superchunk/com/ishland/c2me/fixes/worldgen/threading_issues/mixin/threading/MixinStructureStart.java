package dev.superchunk.com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.atomic.AtomicInteger;

@Mixin(StructureStart.class)
public class MixinStructureStart {

    private final AtomicInteger referencesAtomic = new AtomicInteger();

    /**
     * SuperChunk: start from the count the start is made with. Upstream left the atomic at 0, and
     * every read goes through it, so a start read from disk said that no map leads to it yet and the
     * next save wrote that 0 back: treasure and explorer maps led to structures already mapped.
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void superchunk$startFromSavedCount(Structure structure, ChunkPos chunkPos, int references,
                                                PiecesContainer pieces, CallbackInfo ci) {
        this.referencesAtomic.set(references);
    }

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
