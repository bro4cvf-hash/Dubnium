package com.xgdt.dx12.mixin;

import com.xgdt.dx12.world.PalettedContainerFastHelper;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Phase 2:
 * <ol>
 *   <li>Reuses a {@link ThreadLocal} {@code int[4096]} scratch buffer inside
 *       {@code PalettedContainer.reencodeContents}, eliminating chunk-save
 *       {@code [I} allocation spikes.</li>
 *   <li>Monomorphic fast path for {@code PalettedContainer.get(int)} avoiding
 *       megamorphic {@code BitStorage#get}/{@code Palette#valueFor} dispatch
 *       and {@code Validate.inclusiveBetween} overhead, with full fallback to
 *       vanilla on any unexpected class, null slot, or out-of-bounds index.</li>
 * </ol>
 */
@Mixin(PalettedContainer.class)
public abstract class PalettedContainerFastMixin<T> {

    @Inject(
        method = "reencodeContents(Lnet/minecraft/util/BitStorage;Lnet/minecraft/world/level/chunk/Palette;Lnet/minecraft/world/level/chunk/Palette;)[I",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private static <E> void dx12$reencodeContentsReuse(
            BitStorage storage,
            Palette<E> oldPalette,
            Palette<E> newPalette,
            CallbackInfoReturnable<int[]> cir) {
        cir.setReturnValue(PalettedContainerFastHelper.reencodeContents(storage, oldPalette, newPalette));
    }

    @Redirect(
        method = "get(I)Ljava/lang/Object;",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/util/BitStorage;get(I)I"
        ),
        remap = false
    )
    private int dx12$fastStorageGet(BitStorage storage, int index) {
        if (storage instanceof SimpleBitStorage) {
            PalettedStorageAccessors.SimpleBitStorageAccessor a =
                (PalettedStorageAccessors.SimpleBitStorageAccessor) storage;
            int id = PalettedContainerFastHelper.extractBitStorageIndex(
                a.dx12$getData(),
                a.dx12$getBits(),
                a.dx12$getMask(),
                a.dx12$getSize(),
                a.dx12$getValuesPerLong(),
                a.dx12$getDivideMul(),
                a.dx12$getDivideAdd(),
                a.dx12$getDivideShift(),
                index);
            if (id >= 0) {
                return id;
            }
            return storage.get(index);
        }
        if (storage instanceof ZeroBitStorage) {
            if (index >= 0 && index < storage.getSize()) {
                return 0;
            }
            return storage.get(index);
        }
        return storage.get(index);
    }

    @SuppressWarnings("unchecked")
    @Redirect(
        method = "get(I)Ljava/lang/Object;",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/level/chunk/Palette;valueFor(I)Ljava/lang/Object;"
        ),
        remap = false
    )
    private Object dx12$fastValueFor(Palette<T> palette, int id) {
        if (palette instanceof LinearPalette) {
            PalettedStorageAccessors.LinearPaletteAccessor a =
                (PalettedStorageAccessors.LinearPaletteAccessor) palette;
            Object val = PalettedContainerFastHelper.fastGetFromArray(
                a.dx12$getValues(), a.dx12$getSize(), id);
            if (val != null) {
                return val;
            }
            return palette.valueFor(id);
        }
        if (palette instanceof HashMapPalette) {
            PalettedStorageAccessors.HashMapPaletteAccessor a =
                (PalettedStorageAccessors.HashMapPaletteAccessor) palette;
            PalettedStorageAccessors.BiMapAccessor bi =
                (PalettedStorageAccessors.BiMapAccessor) a.dx12$getValues();
            Object[] byId = bi.dx12$getById();
            Object val = PalettedContainerFastHelper.fastGetFromArray(byId, byId.length, id);
            if (val != null) {
                return val;
            }
            return palette.valueFor(id);
        }
        if (palette instanceof SingleValuePalette) {
            if (id == 0) {
                Object val = ((PalettedStorageAccessors.SingleValuePaletteAccessor) palette).dx12$getValue();
                if (val != null) {
                    return val;
                }
            }
            return palette.valueFor(id);
        }
        return palette.valueFor(id);
    }
}
