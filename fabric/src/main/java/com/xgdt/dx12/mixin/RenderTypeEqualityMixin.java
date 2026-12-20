package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.RenderTypeEquality;
import it.unimi.dsi.fastutil.objects.Object2IntOpenCustomHashMap;
import java.util.List;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Wave 3C (Polydium MC 26.2 port): accelerates {@code drawRenderTypes.indexOf(prepared)} in
 * {@code RenderTypeFeatureRenderer$Group.getOrAddDraw} using an
 * {@link Object2IntOpenCustomHashMap} backed by {@link RenderTypeEquality#STRATEGY} once the
 * group list exceeds {@link RenderTypeEquality#HASH_LOOKUP_THRESHOLD}.
 */
@Mixin(
    targets = "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group",
    remap = false
)
public abstract class RenderTypeEqualityMixin {
    @Unique
    private Object2IntOpenCustomHashMap<PreparedRenderType> dx12$indexMap;

    @Redirect(
        method = "getOrAddDraw(Lnet/minecraft/client/renderer/rendertype/RenderType;)Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;",
        at = @At(
            value = "INVOKE",
            target = "Ljava/util/List;indexOf(Ljava/lang/Object;)I"
        ),
        remap = false
    )
    private int dx12$findRenderType(List<PreparedRenderType> list, Object key) {
        int size = list.size();
        if (size <= RenderTypeEquality.HASH_LOOKUP_THRESHOLD
            || !Dx12Config.getInstance().isRenderTypeHashLookup()
            || !(key instanceof PreparedRenderType prepared)) {
            return list.indexOf(key);
        }
        Object2IntOpenCustomHashMap<PreparedRenderType> map = this.dx12$indexMap;
        if (map == null) {
            map = RenderTypeEquality.newIndexMap(Math.max(16, size * 2));
            for (int i = 0; i < size; i++) {
                map.putIfAbsent(list.get(i), i);
            }
            this.dx12$indexMap = map;
        }
        return map.getInt(prepared);
    }

    @Redirect(
        method = "getOrAddDraw(Lnet/minecraft/client/renderer/rendertype/RenderType;)Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;",
        at = @At(
            value = "INVOKE",
            target = "Ljava/util/List;add(Ljava/lang/Object;)Z",
            ordinal = 1
        ),
        remap = false
    )
    private boolean dx12$addAndIndexRenderType(List<PreparedRenderType> list, Object value) {
        int newIndex = list.size();
        boolean added = list.add((PreparedRenderType) value);
        if (added && this.dx12$indexMap != null && value instanceof PreparedRenderType prepared) {
            this.dx12$indexMap.putIfAbsent(prepared, newIndex);
        }
        return added;
    }
}
