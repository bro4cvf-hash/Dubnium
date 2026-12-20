package com.xgdt.dx12.mixin;

import java.util.List;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Wave 8A: eliminates per-bucket {@code List.of("ChunkSection")} allocation inside
 * {@link ChunkSectionsToRender#renderGroup}.
 */
@Mixin(ChunkSectionsToRender.class)
public class ChunkSectionsToRenderPerfMixin {
    @Unique
    private static final List<String> DX12_CHUNK_SECTION_UNIFORM = List.of("ChunkSection");

    @SuppressWarnings("unchecked")
    @Redirect(
            method = "renderGroup",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/List;of(Ljava/lang/Object;)Ljava/util/List;"),
            require = 0,
            remap = false)
    private static <E> List<E> dx12_cachedChunkSectionUniformList(E element) {
        if ("ChunkSection".equals(element)) {
            return (List<E>) DX12_CHUNK_SECTION_UNIFORM;
        }
        return List.of(element);
    }
}
