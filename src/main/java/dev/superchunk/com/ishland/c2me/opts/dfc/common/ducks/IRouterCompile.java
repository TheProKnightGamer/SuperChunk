package dev.superchunk.com.ishland.c2me.opts.dfc.common.ducks;

/**
 * On {@code RandomState}: compiles its router and climate sampler, replacing the vanilla ones.
 *
 * <p>{@code MixinNoiseConfig} does this when the constructor returns. With Bye?Pregen! installed,
 * {@code MixinNoiseConfigLate} does it instead, after Bye Pregen's own constructor hooks.
 */
public interface IRouterCompile {

    /**
     * Runs once per {@code RandomState}, at the end of its constructor.
     *
     * @param levelSeed the constructor's seed: the new sampler is handed what other mods' constructor
     *                  hooks keep on the sampler object ({@code FabricBiomeApiCompat})
     */
    void superchunk$compileRouter(long levelSeed);
}
