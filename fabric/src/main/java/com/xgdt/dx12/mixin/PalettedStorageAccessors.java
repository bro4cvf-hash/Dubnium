package com.xgdt.dx12.mixin;

import net.minecraft.util.CrudeIncrementalIntIdentityHashBiMap;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.SingleValuePalette;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Direct bytecode field accessors for {@code PalettedContainerFastMixin}.
 *
 * <p>Registered in {@code gl4dx12.mixins.json} as nested mixin interfaces:
 * <ul>
 *   <li>{@code PalettedStorageAccessors$SimpleBitStorageAccessor}</li>
 *   <li>{@code PalettedStorageAccessors$LinearPaletteAccessor}</li>
 *   <li>{@code PalettedStorageAccessors$HashMapPaletteAccessor}</li>
 *   <li>{@code PalettedStorageAccessors$BiMapAccessor}</li>
 *   <li>{@code PalettedStorageAccessors$SingleValuePaletteAccessor}</li>
 * </ul>
 */
public final class PalettedStorageAccessors {
    private PalettedStorageAccessors() {
    }

    @Mixin(SimpleBitStorage.class)
    public interface SimpleBitStorageAccessor {
        @Accessor("data")
        long[] dx12$getData();

        @Accessor("bits")
        int dx12$getBits();

        @Accessor("mask")
        long dx12$getMask();

        @Accessor("size")
        int dx12$getSize();

        @Accessor("valuesPerLong")
        int dx12$getValuesPerLong();

        @Accessor("divideMul")
        int dx12$getDivideMul();

        @Accessor("divideAdd")
        int dx12$getDivideAdd();

        @Accessor("divideShift")
        int dx12$getDivideShift();
    }

    @Mixin(LinearPalette.class)
    public interface LinearPaletteAccessor {
        @Accessor("values")
        Object[] dx12$getValues();

        @Accessor("size")
        int dx12$getSize();
    }

    @Mixin(HashMapPalette.class)
    public interface HashMapPaletteAccessor {
        @Accessor("values")
        CrudeIncrementalIntIdentityHashBiMap<?> dx12$getValues();
    }

    @Mixin(CrudeIncrementalIntIdentityHashBiMap.class)
    public interface BiMapAccessor {
        @Accessor("byId")
        Object[] dx12$getById();
    }

    @Mixin(SingleValuePalette.class)
    public interface SingleValuePaletteAccessor {
        @Accessor("value")
        Object dx12$getValue();
    }
}
