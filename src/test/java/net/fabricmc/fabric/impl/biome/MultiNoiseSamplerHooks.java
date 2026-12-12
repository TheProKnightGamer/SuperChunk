package net.fabricmc.fabric.impl.biome;

/**
 * Test stand-in for the interface the Fabric biome API's mixin adds to {@code Climate.Sampler}
 * (same name and methods; see {@code FabricBiomeSeedTest}). Not part of the mod.
 */
public interface MultiNoiseSamplerHooks {

    void fabric_setSeed(long seed);

    long fabric_getSeed();
}
