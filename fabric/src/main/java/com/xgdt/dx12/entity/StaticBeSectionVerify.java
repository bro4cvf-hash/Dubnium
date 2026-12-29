package com.xgdt.dx12.entity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;

/**
 * Pure per-section skip state and post-extract verification for {@link StaticBlockEntitySectionSkip}.
 */
final class StaticBeSectionVerify {
    static final long DYNAMIC_GRACE_FRAMES = 4L;

    private StaticBeSectionVerify() {}

    static final class SectionState {
        boolean allCovered;
        Object lastMeshList;
        int lastMeshListSize;
        int epoch;
        int storeEpoch;
        boolean xmasFlag;
        int lastGlobalLightCounter;
        int lastGlobalLightFloor;
        long selfSectionKey;
        int selfLightGen;
        long[] neighborSectionKeys;
        int[] neighborLightGens;
        int neighborCount;
        ArrayList<BlockEntity> nonStaticBes;

        void invalidate() {
            this.allCovered = false;
            this.lastMeshList = null;
            this.lastMeshListSize = 0;
            this.neighborCount = 0;
            if (this.nonStaticBes != null) this.nonStaticBes.clear();
        }
    }

    static boolean canSkipSection(
            SectionState s, boolean uploadedNative, boolean batchDirty,
            Object meshList, int meshListSize, int epoch, int storeEpoch,
            boolean xmasFlag, boolean destructionActive, boolean sectionHasDynamic) {
        return s.allCovered && uploadedNative && !batchDirty
            && !destructionActive && !sectionHasDynamic
            && s.lastMeshList == meshList && s.lastMeshListSize == meshListSize
            && s.epoch == epoch && s.storeEpoch == storeEpoch && s.xmasFlag == xmasFlag;
    }

    static boolean isLightValid(
            SectionState s, int globalCounter, int globalFloor,
            boolean fastLightUsable, LongToIntFunction genFn) {
        if (s.lastGlobalLightCounter == globalCounter && s.lastGlobalLightFloor == globalFloor) {
            return true;
        }
        if (!fastLightUsable) return false;
        if (genFn.applyAsInt(s.selfSectionKey) != s.selfLightGen) return false;
        for (int i = 0; i < s.neighborCount; i++) {
            if (genFn.applyAsInt(s.neighborSectionKeys[i]) != s.neighborLightGens[i]) return false;
        }
        s.lastGlobalLightCounter = globalCounter;
        s.lastGlobalLightFloor = globalFloor;
        return true;
    }

    static boolean isDynamicClearable(
            boolean removed, boolean idleNow, long frameSerial, long lastEventFrame) {
        return removed || (idleNow && (frameSerial - lastEventFrame) >= DYNAMIC_GRACE_FRAMES);
    }

    static boolean verifySection(
            StaticBlockEntityCache cache, long secKey, List<BlockEntity> list,
            int frameEpoch, int frameStoreEpoch, boolean frameXmas, float framePartialTick,
            boolean frameFastLight, int frameLightCounter, int frameLightFloor) {
        if (list == null || list.isEmpty()) return false;
        StaticBlockEntitySectionBatch batch = cache.getSectionBatch(secKey);
        if (batch == null || !batch.uploadedNative || batch.dirty || batch.entries.isEmpty()) return false;
        int sx = batch.ox >> 4, sy = batch.oy >> 4, sz = batch.oz >> 4;
        SectionState st = batch.skipState;
        ArrayList<BlockEntity> nonStatic = st.nonStaticBes;
        if (nonStatic != null) nonStatic.clear();
        int verifiedStatic = 0;
        for (int i = 0, n = list.size(); i < n; i++) {
            BlockEntity be = list.get(i);
            BlockPos bp = be.getBlockPos();
            if ((bp.getX() >> 4) != sx || (bp.getY() >> 4) != sy || (bp.getZ() >> 4) != sz) {
                st.invalidate();
                return false;
            }
            if (be instanceof StaticBlockEntityCache.EntryHolder h) {
                StaticBlockEntityCache.CachedEntry e = h.dx12$getStaticBeEntry();
                if (e != null && e.isValid() && e.sectionBatch == batch
                        && e.epoch == frameEpoch && e.storeEpoch == frameStoreEpoch
                        && e.blockState == be.getBlockState()) {
                    verifiedStatic++;
                    continue;
                }
            }
            if (StaticBlockEntityEligibility.getEligibleModelTypeTag(be, be.getBlockState(), framePartialTick)
                    == StaticBlockEntityCache.TAG_NONE) {
                if (nonStatic == null) {
                    nonStatic = new ArrayList<>(4);
                    st.nonStaticBes = nonStatic;
                }
                nonStatic.add(be);
            } else {
                st.invalidate();
                return false;
            }
        }
        if (verifiedStatic != batch.entries.size()) {
            st.invalidate();
            return false;
        }
        st.selfSectionKey = BlockEntityLightCache.packSection(sx, sy, sz);
        st.selfLightGen = frameFastLight ? BlockEntityLightCache.getGenerationByKey(st.selfSectionKey) : 0;
        st.neighborCount = 0;
        for (int i = 0, n = batch.entries.size(); i < n; i++) {
            StaticBlockEntityCache.CachedEntry e = batch.entries.get(i);
            if (e.neighborChest == null || e.neighborSectionKey == st.selfSectionKey) continue;
            boolean dup = false;
            for (int j = 0; j < st.neighborCount; j++) {
                if (st.neighborSectionKeys[j] == e.neighborSectionKey) { dup = true; break; }
            }
            if (dup) continue;
            if (st.neighborSectionKeys == null || st.neighborCount >= st.neighborSectionKeys.length) {
                int cap = st.neighborSectionKeys == null ? 4 : st.neighborSectionKeys.length * 2;
                st.neighborSectionKeys = st.neighborSectionKeys == null ? new long[cap] : Arrays.copyOf(st.neighborSectionKeys, cap);
                st.neighborLightGens = st.neighborLightGens == null ? new int[cap] : Arrays.copyOf(st.neighborLightGens, cap);
            }
            st.neighborSectionKeys[st.neighborCount] = e.neighborSectionKey;
            st.neighborLightGens[st.neighborCount] = frameFastLight ? BlockEntityLightCache.getGenerationByKey(e.neighborSectionKey) : 0;
            st.neighborCount++;
        }
        boolean newlyVerified = !st.allCovered;
        st.lastMeshList = list;
        st.lastMeshListSize = list.size();
        st.epoch = frameEpoch;
        st.storeEpoch = frameStoreEpoch;
        st.xmasFlag = frameXmas;
        st.lastGlobalLightCounter = frameLightCounter;
        st.lastGlobalLightFloor = frameLightFloor;
        st.allCovered = true;
        return newlyVerified;
    }
}
