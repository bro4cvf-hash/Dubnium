package com.xgdt.dx12.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdleBlockEntityTicksTest {

    @Test
    void floatRawBitEqualityDistinguishesSignAndPayload() {
        assertTrue(IdleBlockEntityTicks.isFloatBitsEqual(0.0F, 0.0F));
        assertTrue(IdleBlockEntityTicks.isFloatBitsEqual(1.0F, 1.0F));
        assertTrue(IdleBlockEntityTicks.isFloatBitsEqual(Float.NaN, Float.NaN));
        assertFalse(IdleBlockEntityTicks.isFloatBitsEqual(-0.0F, 0.0F));
        assertFalse(IdleBlockEntityTicks.isFloatBitsEqual(0.0F, 0.1F));

        float nanA = Float.intBitsToFloat(0x7fc00001);
        float nanB = Float.intBitsToFloat(0x7fc00002);
        assertFalse(IdleBlockEntityTicks.isFloatBitsEqual(nanA, nanB));
    }

    @Test
    void doubleRawBitEqualityDistinguishesSignAndPayload() {
        assertTrue(IdleBlockEntityTicks.isDoubleBitsEqual(0.0D, 0.0D));
        assertTrue(IdleBlockEntityTicks.isDoubleBitsEqual(123.456D, 123.456D));
        assertTrue(IdleBlockEntityTicks.isDoubleBitsEqual(Double.NaN, Double.NaN));
        assertFalse(IdleBlockEntityTicks.isDoubleBitsEqual(-0.0D, 0.0D));
        assertFalse(IdleBlockEntityTicks.isDoubleBitsEqual(10.0D, 10.0001D));

        double nanA = Double.longBitsToDouble(0x7ff8000000000001L);
        double nanB = Double.longBitsToDouble(0x7ff8000000000002L);
        assertFalse(IdleBlockEntityTicks.isDoubleBitsEqual(nanA, nanB));
    }

    @Test
    void chestLidMovingMatchesVanillaBranches() {
        assertFalse(IdleBlockEntityTicks.isChestLidMoving(false, 0.0F));
        assertTrue(IdleBlockEntityTicks.isChestLidMoving(false, 0.1F));
        assertTrue(IdleBlockEntityTicks.isChestLidMoving(false, 1.0F));

        assertTrue(IdleBlockEntityTicks.isChestLidMoving(true, 0.0F));
        assertTrue(IdleBlockEntityTicks.isChestLidMoving(true, 0.9F));
        assertFalse(IdleBlockEntityTicks.isChestLidMoving(true, 1.0F));
    }

    @Test
    void chestLidIdleSkipsOnlyWhenSettledAndBitEqual() {
        assertTrue(IdleBlockEntityTicks.isChestLidIdle(false, 0.0F, 0.0F));
        assertTrue(IdleBlockEntityTicks.isChestLidIdle(true, 1.0F, 1.0F));

        assertFalse(IdleBlockEntityTicks.isChestLidIdle(false, 0.1F, 0.0F));
        assertFalse(IdleBlockEntityTicks.isChestLidIdle(true, 0.9F, 1.0F));
        assertFalse(IdleBlockEntityTicks.isChestLidIdle(false, -0.0F, 0.0F));
        assertFalse(IdleBlockEntityTicks.isChestLidIdle(false, 0.5F, 0.5F));
        assertFalse(IdleBlockEntityTicks.isChestLidIdle(true, 0.5F, 0.5F));
    }

    @Test
    void shouldSkipChestLidTickHonorsGates() {
        assertTrue(IdleBlockEntityTicks.shouldSkipChestLidTick(true, false, true, false, 0.0F, 0.0F));
        assertFalse(IdleBlockEntityTicks.shouldSkipChestLidTick(false, false, true, false, 0.0F, 0.0F));
        assertFalse(IdleBlockEntityTicks.shouldSkipChestLidTick(true, true, true, false, 0.0F, 0.0F));
        assertFalse(IdleBlockEntityTicks.shouldSkipChestLidTick(true, false, false, false, 0.0F, 0.0F));
        assertFalse(IdleBlockEntityTicks.shouldSkipChestLidTick(true, false, true, true, 0.0F, 0.0F));
    }

    @Test
    void shouldSkipSpawnerTickHonorsGatesAndRawBits() {
        assertTrue(IdleBlockEntityTicks.shouldSkipSpawnerTick(true, true, 45.0D, 45.0D, false));
        assertFalse(IdleBlockEntityTicks.shouldSkipSpawnerTick(false, true, 45.0D, 45.0D, false));
        assertFalse(IdleBlockEntityTicks.shouldSkipSpawnerTick(true, false, 45.0D, 45.0D, false));
        assertFalse(IdleBlockEntityTicks.shouldSkipSpawnerTick(true, true, 45.0D, 45.0D, true));
        assertFalse(IdleBlockEntityTicks.shouldSkipSpawnerTick(true, true, 44.0D, 45.0D, false));
        assertFalse(IdleBlockEntityTicks.shouldSkipSpawnerTick(true, true, -0.0D, 0.0D, false));

        assertTrue(IdleBlockEntityTicks.shouldSkipSpawnerTick(true, true, 45.0F, 45.0F, false));
        assertFalse(IdleBlockEntityTicks.shouldSkipSpawnerTick(true, true, -0.0F, 0.0F, false));
    }
}
