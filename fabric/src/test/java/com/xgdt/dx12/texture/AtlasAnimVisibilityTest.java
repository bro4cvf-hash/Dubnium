package com.xgdt.dx12.texture;

import com.xgdt.dx12.texture.mixinhelp.AtlasAnimVisibility;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AtlasAnimVisibilityTest {

    private static AtlasAnimVisibility createBlockTracker(int graceFrames) {
        AtlasAnimVisibility vis = new AtlasAnimVisibility(graceFrames);
        Object[] keys = { new Object(), new Object(), new Object() };
        float[] u0 = { 0.0f, 0.25f, 0.8f };
        float[] v0 = { 0.0f, 0.25f, 0.8f };
        float[] u1 = { 0.1f, 0.35f, 0.7f }; // idx 2 has invalid inverted rect -> alwaysVisible
        float[] v1 = { 0.1f, 0.35f, 0.9f };
        boolean[] valid = { true, true, true };
        vis.rebuild(3, false, keys, u0, v0, u1, v1, valid);
        return vis;
    }

    @Test
    void builtVisiblePersistsAcrossFrames() {
        AtlasAnimVisibility vis = createBlockTracker(0);
        int f1 = vis.advanceFrame();
        assertFalse(vis.shouldUpload(0, f1, true));

        vis.markBuiltVisible(0);
        int f2 = vis.advanceFrame();
        assertTrue(vis.shouldUpload(0, f2, true));
        assertTrue(vis.consumeForceUpload(0));
        assertFalse(vis.consumeForceUpload(0));

        // Still visible far past DYNAMIC_TTL_FRAMES.
        int fLater = f2 + 100;
        assertTrue(vis.shouldUpload(0, fLater, true));
        assertFalse(vis.consumeForceUpload(0));
    }

    @Test
    void dynamicTtlExpiresAndSetsForceUploadOnResume() {
        AtlasAnimVisibility vis = createBlockTracker(0);
        int f1 = vis.advanceFrame();
        vis.markDynamicVisible(1);
        assertTrue(vis.shouldUpload(1, f1, true));

        int fStill = f1 + AtlasAnimVisibility.DYNAMIC_TTL_FRAMES;
        assertTrue(vis.shouldUpload(1, fStill, true));

        int fExpired = fStill + 1;
        assertFalse(vis.shouldUpload(1, fExpired, true));

        // Advance frame counter so markDynamicVisible stamps the resumed frame.
        int fResume = fExpired;
        while (vis.currentFrame() < fResume) {
            vis.advanceFrame();
        }
        vis.markDynamicVisible(1);
        assertTrue(vis.shouldUpload(1, fResume, true));
        assertTrue(vis.consumeForceUpload(1));
    }

    @Test
    void failOpenAtlasAndInvalidUvAlwaysVisible() {
        AtlasAnimVisibility blockVis = createBlockTracker(0);
        int f1 = blockVis.advanceFrame();
        assertTrue(blockVis.shouldUpload(2, f1, true));

        AtlasAnimVisibility itemVis = new AtlasAnimVisibility(0);
        itemVis.rebuild(2, true, null, null, null, null, null, null);
        assertTrue(itemVis.isFailOpenAtlas());
        assertTrue(itemVis.shouldUpload(0, itemVis.advanceFrame(), true));
        assertTrue(itemVis.shouldUpload(1, itemVis.advanceFrame(), false));
    }

    @Test
    void uvLookupHitAndMissBehavior() {
        AtlasAnimVisibility vis = createBlockTracker(0);
        int f1 = vis.advanceFrame();
        assertTrue(vis.markVisibleByUv(0.02f, 0.02f, 0.05f, 0.05f, false));
        assertTrue(vis.shouldUpload(0, f1, true));

        // Miss returns false without crashing or freezing valid sprites.
        assertFalse(vis.markVisibleByUv(0.55f, 0.55f, 0.60f, 0.60f, false));
        assertFalse(vis.shouldUpload(1, f1, true));
    }

    @Test
    void graceWindowAndReset() {
        AtlasAnimVisibility vis = createBlockTracker(5);
        for (int i = 1; i <= 5; i++) {
            assertTrue(vis.shouldUpload(0, vis.advanceFrame(), true));
        }
        int f6 = vis.advanceFrame();
        assertFalse(vis.shouldUpload(0, f6, true));

        vis.markBuiltVisible(0);
        assertTrue(vis.shouldUpload(0, f6, true));

        vis.reset();
        assertTrue(vis.isFailOpenAtlas());
        assertTrue(vis.shouldUpload(0, 100, true));
    }
}
