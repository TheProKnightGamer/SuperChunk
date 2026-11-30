package dev.superchunk.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.superchunk.chunkio.ExistingRegionFiles;
import dev.superchunk.com.ishland.c2me.base.mixin.access.IRegionBasedStorage;
import dev.superchunk.worldgen.ForeignHooks;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@link ExistingRegionFiles}: a region lookup for reads that leaves a missing file missing.
 *
 * <p>The check sits inside the game's {@code getRegionFile}, after its cache lookup and on the
 * path it computed itself, so nothing here assumes how region files are named. It only acts while
 * {@link #superchunk$existingRegionFile} is on the stack; the game's own callers never see null.
 */
@Mixin(RegionFileStorage.class)
public abstract class MixinRegionFileStorageExisting implements ExistingRegionFiles {

    @Unique
    private static byte superchunk$regionHooks;

    /** Set for the length of one lookup. A storage is used by one thread at a time (its IO thread). */
    @Unique
    private boolean superchunk$lookupOnly;

    @Override
    public RegionFile superchunk$existingRegionFile(ChunkPos pos) throws IOException {
        if (!ExistingRegionFiles.ENABLED) {
            return ((IRegionBasedStorage) this).invokeGetRegionFile(pos);
        }
        byte state = superchunk$regionHooks;
        if (state == ForeignHooks.UNKNOWN) {
            // the class constant loads RegionFile, so its scan exists before the question is asked
            state = ForeignHooks.classState("The region lookup that does not create files (RegionFileStorage.getRegionFile)",
                    RegionFileStorage.class.getName(), RegionFile.class.getName());
            superchunk$regionHooks = state;
        }
        if (state != ForeignHooks.CLEAR) {
            return ((IRegionBasedStorage) this).invokeGetRegionFile(pos);
        }
        this.superchunk$lookupOnly = true;
        try {
            return ((IRegionBasedStorage) this).invokeGetRegionFile(pos);
        } finally {
            this.superchunk$lookupOnly = false;
        }
    }

    /**
     * Just before the game constructs the {@code RegionFile} (which creates the file). Only a file
     * known to be absent is skipped: if its existence cannot be determined, the game opens it as before.
     */
    @Inject(method = "getRegionFile", at = @At(value = "NEW", target = "net/minecraft/world/level/chunk/storage/RegionFile"),
            cancellable = true, require = 0)
    private void superchunk$leaveMissingFileMissing(ChunkPos pos, CallbackInfoReturnable<RegionFile> cir, @Local Path path) {
        if (this.superchunk$lookupOnly && Files.notExists(path)) {
            cir.setReturnValue(null);
        }
    }
}
