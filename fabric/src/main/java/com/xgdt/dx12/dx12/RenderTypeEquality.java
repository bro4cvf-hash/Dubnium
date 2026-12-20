package com.xgdt.dx12.dx12;

import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.objects.Object2IntOpenCustomHashMap;
import java.util.Objects;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;

/**
 * Wave 3C (Polydium MC 26.2 port): fast {@link Hash.Strategy} for {@link PreparedRenderType}
 * using reference identity on {@code pipeline()} plus value equality on scissor state, dynamic
 * transforms, output target, and textures.
 *
 * <p>Used by {@code RenderTypeEqualityMixin} to replace linear {@code List.indexOf} scans in
 * {@code RenderTypeFeatureRenderer$Group} with an {@link Object2IntOpenCustomHashMap} once the
 * group list exceeds {@link #HASH_LOOKUP_THRESHOLD}.
 */
public final class RenderTypeEquality implements Hash.Strategy<PreparedRenderType> {
    public static final int HASH_LOOKUP_THRESHOLD = 8;
    public static final Hash.Strategy<PreparedRenderType> STRATEGY = new RenderTypeEquality();

    private RenderTypeEquality() {
    }

    public static Object2IntOpenCustomHashMap<PreparedRenderType> newIndexMap(int expectedSize) {
        Object2IntOpenCustomHashMap<PreparedRenderType> map =
            new Object2IntOpenCustomHashMap<>(expectedSize, STRATEGY);
        map.defaultReturnValue(-1);
        return map;
    }

    @Override
    public int hashCode(PreparedRenderType o) {
        if (o == null) {
            return 0;
        }
        int h = System.identityHashCode(o.pipeline());
        h = 31 * h + Objects.hashCode(o.scissorState());
        h = 31 * h + Objects.hashCode(o.dynamicTransforms());
        h = 31 * h + Objects.hashCode(o.outputTarget());
        h = 31 * h + Objects.hashCode(o.textures());
        return h;
    }

    @Override
    public boolean equals(PreparedRenderType a, PreparedRenderType b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.pipeline() == b.pipeline()
            && Objects.equals(a.scissorState(), b.scissorState())
            && Objects.equals(a.dynamicTransforms(), b.dynamicTransforms())
            && Objects.equals(a.outputTarget(), b.outputTarget())
            && Objects.equals(a.textures(), b.textures());
    }
}
