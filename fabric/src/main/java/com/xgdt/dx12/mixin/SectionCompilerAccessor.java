package com.xgdt.dx12.mixin;

import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Zero-reflection accessors for {@link SectionCompiler} internals used by direct meshing.
 */
@Mixin(value = SectionCompiler.class, remap = false)
public interface SectionCompilerAccessor {
    @Accessor("ambientOcclusion")
    boolean dx12$ambientOcclusion();

    @Accessor("cutoutLeaves")
    boolean dx12$cutoutLeaves();

    @Accessor("blockModelSet")
    BlockStateModelSet dx12$blockModelSet();

    @Accessor("fluidModelSet")
    FluidStateModelSet dx12$fluidModelSet();

    @Accessor("blockColors")
    BlockColors dx12$blockColors();
}
