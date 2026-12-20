package com.xgdt.dx12.cull;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx12.dx12.ReloadInvalidationHook;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CullBoxMemoTest {

    private static final class FixedBoundsRenderer {}

    private static final class CustomBoundsRenderer {
        @SuppressWarnings("unused")
        public AABB getRenderBoundingBox(BlockEntity be) {
            return new AABB(0.0, 0.0, 0.0, 2.0, 2.0, 2.0);
        }
    }

    @BeforeEach
    void setUp() {
        BlockEntityCullBox.resetEpochForTest();
    }

    @Test
    void moveMemoHitReturnsSameInstance() {
        CullBoxMemo memo = new CullBoxMemo();
        AABB base = new AABB(0.0, 0.0, 0.0, 1.0, 2.0, 1.0);

        AABB first = memo.move(base, 1.5, 2.0, -3.5);
        AABB second = memo.move(base, 1.5, 2.0, -3.5);

        assertSame(first, second);
        assertEquals(1.5, first.minX);
        assertEquals(2.0, first.minY);
        assertEquals(-3.5, first.minZ);
        assertEquals(2.5, first.maxX);
        assertEquals(4.0, first.maxY);
        assertEquals(-2.5, first.maxZ);
        assertNull(memo.move(null, 0.0, 0.0, 0.0));
    }

    @Test
    void moveBitExactDeltaMismatchInvalidatesEntry() {
        CullBoxMemo memo = new CullBoxMemo();
        AABB base = new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);

        AABB posZero = memo.move(base, +0.0, 0.0, 0.0);
        AABB negZero = memo.move(base, -0.0, 0.0, 0.0);
        assertNotSame(posZero, negZero);

        AABB shifted = memo.move(base, Math.nextUp(0.0), 0.0, 0.0);
        assertNotSame(negZero, shifted);

        AABB nanA = memo.move(base, Double.longBitsToDouble(0x7ff8_0000_0000_0001L), 0.0, 0.0);
        AABB nanB = memo.move(base, Double.longBitsToDouble(0x7ff8_0000_0000_0002L), 0.0, 0.0);
        assertNotSame(nanA, nanB);
    }

    @Test
    void moveBaseRefMismatchInvalidatesEntry() {
        CullBoxMemo memo = new CullBoxMemo();
        AABB baseA = new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);
        AABB baseB = new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);

        AABB resA = memo.move(baseA, 2.0, 3.0, 4.0);
        AABB resB = memo.move(baseB, 2.0, 3.0, 4.0);

        assertEquals(resA, resB);
        assertNotSame(resA, resB);
    }

    @Test
    void inflateMemoHitAndMismatchWorkIndependentlyOfMove() {
        CullBoxMemo memo = new CullBoxMemo();
        AABB base = new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0);

        AABB inf1 = memo.inflate(base, 0.5);
        AABB moved = memo.move(base, 1.0, 0.0, 0.0);
        AABB inf2 = memo.inflate(base, 0.5);
        assertSame(inf1, inf2);
        assertNotSame(inf1, moved);

        AABB infPosZero = memo.inflate(base, +0.0);
        AABB infNegZero = memo.inflate(base, -0.0);
        assertNotSame(infPosZero, infNegZero);

        memo.reset();
        AABB infAfterReset = memo.inflate(base, -0.0);
        assertNotSame(infNegZero, infAfterReset);
    }

    @Test
    void blockEntityCullBoxCachesFixedBoundsAndInvalidatesOnEpochBump() {
        assertTrue(BlockEntityCullBox.isFixedBounds(FixedBoundsRenderer.class));
        assertFalse(BlockEntityCullBox.isFixedBounds(CustomBoundsRenderer.class));
        assertFalse(BlockEntityCullBox.isFixedBounds(null));

        BlockEntityCullBox.BoxSlot slot = new BlockEntityCullBox.BoxSlot();
        BlockPos pos = new BlockPos(10, 64, -5);

        AABB first = BlockEntityCullBox.getOrCompute(slot, pos, FixedBoundsRenderer.class);
        AABB second = BlockEntityCullBox.getOrCompute(slot, pos, FixedBoundsRenderer.class);
        assertSame(first, second);
        assertEquals(new AABB(pos), first);

        // Epoch bump invalidates cached box
        int nextEpoch = BlockEntityCullBox.bumpEpoch();
        assertEquals(2, nextEpoch);
        AABB afterBump = BlockEntityCullBox.getOrCompute(slot, pos, FixedBoundsRenderer.class);
        assertNotSame(first, afterBump);
        assertSame(afterBump, BlockEntityCullBox.getOrCompute(slot, pos, FixedBoundsRenderer.class));

        // Resource reload listener also bumps epoch and invalidates cache
        ReloadInvalidationHook.notifyResourceReload();
        assertEquals(3, BlockEntityCullBox.currentEpoch());
        AABB afterReload = BlockEntityCullBox.getOrCompute(slot, pos, FixedBoundsRenderer.class);
        assertNotSame(afterBump, afterReload);

        // Non-fixed-bounds renderer bypasses cache
        AABB customA = BlockEntityCullBox.getOrCompute(slot, pos, CustomBoundsRenderer.class);
        AABB customB = BlockEntityCullBox.getOrCompute(slot, pos, CustomBoundsRenderer.class);
        assertNotSame(customA, customB);
    }
}
