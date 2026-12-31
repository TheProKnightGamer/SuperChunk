package dev.superchunk.com.ishland.c2me.opts.dfc.mixin;

import dev.superchunk.com.ishland.c2me.base.mixin.access.IChunkNoiseSampler;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.ast.EvalType;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.ducks.IFastCacheLike;
import dev.superchunk.worldgen.LazyFlatCache;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

// Yarn ChunkNoiseSampler.FlatCache -> Mojmap NoiseChunk.FlatCache
// Yarn fields: field_36611 -> this$0 (NoiseChunk), cache -> values, delegate -> noiseFiller
// Yarn BiomeCoords.fromBlock -> Mojmap QuartPos.fromBlock; getStartBiomeX/Z -> firstNoiseX/firstNoiseZ
@Mixin(NoiseChunk.FlatCache.class)
public abstract class MixinChunkNoiseSamplerFlatCache implements IFastCacheLike {

    @Shadow @Final NoiseChunk this$0;

    @Shadow @Final double[][] values;

    @Mutable
    @Shadow @Final private DensityFunction noiseFiller;

    /** Verify mode of {@link LazyFlatCache}: what vanilla's constructor computes. */
    private double[][] superchunk$expected;

    /**
     * SuperChunk: a value is worked out when it is first read ({@link LazyFlatCache}); until then its
     * place holds NaN. A NaN rather than a flag beside it, so that whoever finds a number has the
     * right one, whichever thread put it there. (A function that is NaN at a column is asked again
     * at each read, and answers the same.)
     */
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/levelgen/DensityFunction;compute(Lnet/minecraft/world/level/levelgen/DensityFunction$FunctionContext;)D"))
    private double superchunk$fillOnFirstRead(DensityFunction filler, DensityFunction.FunctionContext pos, Operation<Double> original) {
        if (!LazyFlatCache.ENABLED) {
            return original.call(filler, pos);
        }
        if (LazyFlatCache.VERIFY) {
            if (this.superchunk$expected == null) {
                this.superchunk$expected = new double[this.values.length][this.values.length];
            }
            final int k = QuartPos.fromBlock(pos.blockX()) - ((IChunkNoiseSampler) this.this$0).getStartBiomeX();
            final int l = QuartPos.fromBlock(pos.blockZ()) - ((IChunkNoiseSampler) this.this$0).getStartBiomeZ();
            this.superchunk$expected[k][l] = original.call(filler, pos);
            LazyFlatCache.putOff();
        }
        return Double.NaN;
    }

    /** The value at {@code [k][l]}, which must be inside the array, worked out if it is not there yet. */
    private double superchunk$value(int k, int l) {
        final double value = this.values[k][l];
        return value == value ? value : this.superchunk$fill(k, l);
    }

    private double superchunk$fill(int k, int l) {
        // as vanilla's constructor does
        final int blockX = QuartPos.toBlock(((IChunkNoiseSampler) this.this$0).getStartBiomeX() + k);
        final int blockZ = QuartPos.toBlock(((IChunkNoiseSampler) this.this$0).getStartBiomeZ() + l);
        final double value = this.noiseFiller.compute(new DensityFunction.SinglePointContext(blockX, 0, blockZ));
        if (LazyFlatCache.VERIFY && this.superchunk$expected != null) {
            LazyFlatCache.filled(value, this.superchunk$expected[k][l], blockX, blockZ);
        }
        this.values[k][l] = value;
        return value;
    }

    @ModifyReturnValue(method = "compute", at = @At("RETURN"))
    private double superchunk$fillForCompute(double original, DensityFunction.FunctionContext context) {
        if (original == original) {
            return original;
        }
        final int k = QuartPos.fromBlock(context.blockX()) - ((IChunkNoiseSampler) this.this$0).getStartBiomeX();
        final int l = QuartPos.fromBlock(context.blockZ()) - ((IChunkNoiseSampler) this.this$0).getStartBiomeZ();
        final int m = this.values.length;
        return k >= 0 && l >= 0 && k < m && l < m ? this.superchunk$value(k, l) : original;
    }

    @Override
    public double c2me$getCached(int x, int y, int z, EvalType evalType) {
        int i = QuartPos.fromBlock(x);
        int j = QuartPos.fromBlock(z);
        int k = i - ((IChunkNoiseSampler) this.this$0).getStartBiomeX();
        int l = j - ((IChunkNoiseSampler) this.this$0).getStartBiomeZ();
        int m = this.values.length;
        if (k >= 0 && l >= 0 && k < m && l < m) {
            return this.superchunk$value(k, l);
        } else {
            return Double.longBitsToDouble(CACHE_MISS_NAN_BITS);
        }
    }

    @Override
    public boolean c2me$getCached(double[] res, int[] x, int[] y, int[] z, EvalType evalType) {
        for (int i = 0; i < res.length; i ++) {
            int i1 = QuartPos.fromBlock(x[i]);
            int j1 = QuartPos.fromBlock(z[i]);
            int k = i1 - ((IChunkNoiseSampler) this.this$0).getStartBiomeX();
            int l = j1 - ((IChunkNoiseSampler) this.this$0).getStartBiomeZ();
            int m = this.values.length;
            if (k >= 0 && l >= 0 && k < m && l < m) {
                res[i] = this.superchunk$value(k, l);
            } else {
                return false; // partial hit possible
            }
        }
        return true;
    }

    @Override
    public void c2me$cache(int x, int y, int z, EvalType evalType, double cached) {
        // nop
    }

    @Override
    public void c2me$cache(double[] res, int[] x, int[] y, int[] z, EvalType evalType) {
        // nop
    }

    @Override
    public DensityFunction c2me$getDelegate() {
        return this.noiseFiller;
    }

    @Override
    public DensityFunction c2me$withDelegate(DensityFunction delegate) {
        this.noiseFiller = delegate;
        return this;
    }
}
