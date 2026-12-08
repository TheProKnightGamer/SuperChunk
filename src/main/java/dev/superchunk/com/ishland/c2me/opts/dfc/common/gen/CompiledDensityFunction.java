package dev.superchunk.com.ishland.c2me.opts.dfc.common.gen;

import com.google.common.base.Suppliers;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.ast.EvalType;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.ducks.IArrayCacheCapable;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.ducks.IBlendingAwareVisitor;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.ducks.IFastCacheLike;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.util.ArrayCache;
import dev.superchunk.com.ishland.c2me.opts.dfc.common.vif.EachApplierVanillaInterface;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.DensityFunction;

import java.util.List;
import java.util.ListIterator;
import java.util.Objects;
import java.util.function.Supplier;

public class CompiledDensityFunction extends SubCompiledDensityFunction {

    private final CompiledEntry compiledEntry;

    public CompiledDensityFunction(CompiledEntry compiledEntry, DensityFunction blendingFallback) {
        super(compiledEntry, compiledEntry, blendingFallback);
        this.compiledEntry = Objects.requireNonNull(compiledEntry);
    }

    private CompiledDensityFunction(CompiledEntry compiledEntry, Supplier<DensityFunction> blendingFallback) {
        super(compiledEntry, compiledEntry, blendingFallback);
        this.compiledEntry = Objects.requireNonNull(compiledEntry);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        if (visitor instanceof IBlendingAwareVisitor blendingAwareVisitor && blendingAwareVisitor.c2me$isBlendingEnabled()) {
            DensityFunction fallback1 = this.getFallback();
            if (fallback1 == null) {
                throw new IllegalStateException("blendingFallback is no more");
            }
            return fallback1.mapAll(visitor);
        }
        boolean modified = false;
        List<Object> args = this.compiledEntry.getArgs();
        for (ListIterator<Object> iterator = args.listIterator(); iterator.hasNext(); ) {
            Object next = iterator.next();
            if (next instanceof DensityFunction df) {
                if (!(df instanceof IFastCacheLike)) {
                    DensityFunction applied = df.mapAll(visitor);
                    if (df != applied) {
                        iterator.set(applied);
                        modified = true;
                    }
                }
            }
            if (next instanceof DensityFunction.NoiseHolder noise) {
                DensityFunction.NoiseHolder applied = visitor.visitNoise(noise);
                if (noise != applied) {
                    iterator.set(applied);
                    modified = true;
                }
            }
        }

        for (ListIterator<Object> iterator = args.listIterator(); iterator.hasNext(); ) {
            Object next = iterator.next();
            if (next instanceof IFastCacheLike cacheLike) {
                DensityFunction applied = visitor.apply(cacheLike);
                if (applied == cacheLike.c2me$getDelegate()) {
                    iterator.set(null); // cache removed
                    modified = true;
                } else if (applied instanceof IFastCacheLike newCacheLike) {
                    iterator.set(newCacheLike);
                    modified = true;
                } else {
                    // SuperChunk: a visitor that is not one of the game's own put something else in
                    // a cache marker's place (on NeoForge 1.21.1 Better Cubic Chunks swaps the 2D
                    // caches for a per-column memo, GitHub #42; on Forge the same was needed for
                    // DH Turbo, GitHub #46). The compiled code can only hold a
                    // marker there, so hand the visitor the vanilla tree this was compiled from:
                    // the result is what it would get without the compiler. Throwing here made
                    // every such mod fall back or fail.
                    DensityFunction vanilla = this.getFallback();
                    if (vanilla == null) {
                        throw new UnsupportedOperationException("Unsupported transformation on Wrapping node");
                    }
                    return vanilla.mapAll(visitor);
                }
            }
        }

        Supplier<DensityFunction> fallback = this.blendingFallback != null ? Suppliers.memoize(() -> {
            DensityFunction densityFunction = this.blendingFallback.get();
            return densityFunction != null ? densityFunction.mapAll(visitor) : null;
        }) : null;
        if (fallback != this.blendingFallback) {
            modified = true;
        }
        if (modified) {
            CompiledDensityFunction mapped = new CompiledDensityFunction(this.compiledEntry.newInstance(args), fallback);
            // SuperChunk GPU (Stage 3b): NoiseChunk mapAll's the router per chunk to
            // rebind cache markers to its runtime caches. The GPU kernel inlines those
            // (pass-through) markers, so it is independent of that rebinding -> carry the
            // GPU delegate forward, otherwise every per-chunk sampler would lose GPU
            // routing (the delegate is only attached to the pre-mapAll instance).
            mapped.c2me$copyGpuDelegateFrom(this);
            mapped.superchunk$setOrigin(this.superchunk$origin());
            return mapped;
        } else {
            return this;
        }
    }

    /** SuperChunk cell sign skip: the generated class (instances of one class share the field order). */
    public Class<?> superchunk$entryClass() {
        return this.compiledEntry.getClass();
    }

    /** SuperChunk cell sign skip: this instance's field values, in the generated class's field order. */
    public List<Object> superchunk$args() {
        return this.compiledEntry.getArgs();
    }

}
