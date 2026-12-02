package dev.superchunk.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.superchunk.worldgen.FlatFill;
import dev.superchunk.worldgen.ForeignHooks;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * The superflat layer fill a layer at a time ({@link FlatFill}). Stands down to the game's loop when another mod
 * hooks the fill, the block writes it makes, or the heightmap updates.
 */
@Mixin(FlatLevelSource.class)
public abstract class MixinFlatLevelSourceFill {

    /** The column of this generator's layers, for the world height it was last used at. */
    @Unique
    private FlatFill.Column superchunk$flatColumn;

    @Unique
    private static volatile byte superchunk$flatHooks;

    @WrapMethod(method = "fillFromNoise", require = 0)
    private CompletableFuture<ChunkAccess> superchunk$layerFill(Executor executor, Blender blender, RandomState randomState,
            StructureManager structureManager, ChunkAccess chunk, Operation<CompletableFuture<ChunkAccess>> original) {
        if (!FlatFill.ENABLED) {
            return original.call(executor, blender, randomState, structureManager, chunk);
        }
        byte state = superchunk$flatHooks;
        if (state == ForeignHooks.UNKNOWN) {
            state = ForeignHooks.state("The superflat layer fill (FlatLevelSource.fillFromNoise)",
                    "net.minecraft.world.level.levelgen.FlatLevelSource#fillFromNoise",
                    "net.minecraft.world.level.chunk.ProtoChunk#setBlockState",
                    "net.minecraft.world.level.chunk.LevelChunkSection#setBlockState",
                    "net.minecraft.world.level.chunk.PalettedContainer#getAndSet",
                    "net.minecraft.world.level.chunk.PalettedContainer#getAndSetUnchecked",
                    "net.minecraft.world.level.levelgen.Heightmap#update");
            if (state != ForeignHooks.UNKNOWN) {
                superchunk$flatHooks = state;
            }
        }
        if (state != ForeignHooks.CLEAR) {
            return original.call(executor, blender, randomState, structureManager, chunk);
        }
        List<BlockState> layers = ((FlatLevelSource) (Object) this).settings().getLayers();
        FlatFill.Column column = FlatFill.column(this.superchunk$flatColumn, layers, chunk);
        if (column == null) {
            return original.call(executor, blender, randomState, structureManager, chunk);
        }
        this.superchunk$flatColumn = column;
        if (FlatFill.VERIFY) {
            String why = FlatFill.ineligible(chunk, column);
            Object[] before = layers.toArray();
            CompletableFuture<ChunkAccess> result = original.call(executor, blender, randomState, structureManager, chunk);
            if (why != null) {
                FlatFill.fellBack(chunk, why);
            } else if (FlatFill.listHeldDuring(chunk, column, layers, before)) {
                FlatFill.verify(chunk, column);
            }
            return result;
        }
        if (FlatFill.fill(chunk, column)) {
            return CompletableFuture.completedFuture(chunk);
        }
        return original.call(executor, blender, randomState, structureManager, chunk);
    }
}
