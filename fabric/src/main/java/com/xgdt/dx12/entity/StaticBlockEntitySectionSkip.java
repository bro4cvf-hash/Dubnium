package com.xgdt.dx12.entity;

import com.xgdt.dx12.config.Dx12Config;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/**
 * O(sections) CPU skip for {@code LevelExtractor.extractVisibleBlockEntities}.
 * Bypasses the per-BE loop for fully-resident, uploaded, clean static sections.
 */
public final class StaticBlockEntitySectionSkip {
    public static final boolean ENABLED =
        !"false".equalsIgnoreCase(System.getProperty("dx12.beSectionSkip", "true"));

    private static final StaticBlockEntitySectionSkip INSTANCE = new StaticBlockEntitySectionSkip();

    public static StaticBlockEntitySectionSkip getInstance() { return INSTANCE; }

    private static final class ActiveDynamic {
        final BlockEntity be;
        long selfSectionKey;
        long neighborSectionKey;
        boolean hasNeighbor;
        long lastEventFrame;
        ActiveDynamic(BlockEntity be, long selfKey, long neighborKey, boolean hasNeighbor, long frame) {
            this.be = be; this.selfSectionKey = selfKey;
            this.neighborSectionKey = neighborKey; this.hasNeighbor = hasNeighbor;
            this.lastEventFrame = frame;
        }
    }

    private static final class PendingEvent {
        final BlockEntity be;
        final long selfKey, neighborKey;
        final boolean hasNeighbor;
        PendingEvent(BlockEntity be, long selfKey, long neighborKey, boolean hasNeighbor) {
            this.be = be; this.selfKey = selfKey;
            this.neighborKey = neighborKey; this.hasNeighbor = hasNeighbor;
        }
    }

    private static final class PendingVerify {
        long secKey;
        List<BlockEntity> list;
    }

    private final ConcurrentLinkedQueue<Long> pendingDirtySections = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Long> pendingDirtyChunks = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<PendingEvent> pendingEvents = new ConcurrentLinkedQueue<>();
    private final ArrayList<ActiveDynamic> activeDynamics = new ArrayList<>();
    private final ReferenceOpenHashSet<BlockEntity> activeDynamicSet = new ReferenceOpenHashSet<>();
    private final LongOpenHashSet activeDynamicSections = new LongOpenHashSet();
    private final ArrayList<PendingVerify> pendingVerifies = new ArrayList<>();
    private int pendingVerifyCount = 0;

    private boolean frameActive;
    private boolean frameDestructionActive;
    private boolean frameFastLight;
    private int frameEpoch;
    private int frameStoreEpoch;
    private boolean frameXmas;
    private int frameLightCounter;
    private int frameLightFloor;
    private long frameSerial;
    private float framePartialTick;

    private long statSectionSkips;
    private long statSectionMisses;
    private long statSkippedBes;
    private long statVerifiedSections;

    private StaticBlockEntitySectionSkip() {}

    public void enqueueDirtySectionForBlockPos(long posKey) {
        int bx = BlockPos.getX(posKey), by = BlockPos.getY(posKey), bz = BlockPos.getZ(posKey);
        int sx = bx >> 4, sy = by >> 4, sz = bz >> 4;
        this.pendingDirtySections.add(StaticBlockEntitySectionBatch.packSectionKey(sx, sy, sz));
        int lx = bx & 15, lz = bz & 15;
        if (lx == 0) this.pendingDirtySections.add(StaticBlockEntitySectionBatch.packSectionKey(sx - 1, sy, sz));
        else if (lx == 15) this.pendingDirtySections.add(StaticBlockEntitySectionBatch.packSectionKey(sx + 1, sy, sz));
        if (lz == 0) this.pendingDirtySections.add(StaticBlockEntitySectionBatch.packSectionKey(sx, sy, sz - 1));
        else if (lz == 15) this.pendingDirtySections.add(StaticBlockEntitySectionBatch.packSectionKey(sx, sy, sz + 1));
    }

    public void enqueueDirtyChunk(int cx, int cz) {
        this.pendingDirtyChunks.add(StaticBlockEntityCache.packChunkKey(cx, cz));
    }

    public static void onChestEvent(ChestBlockEntity chest) {
        if (!ENABLED || chest == null) return;
        Level level = chest.getLevel();
        if (level == null || !level.isClientSide()) return;
        BlockPos pos = chest.getBlockPos();
        long selfKey = StaticBlockEntitySectionBatch.packSectionKey(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        long neighborKey = 0L;
        boolean hasNeighbor = false;
        BlockState state = chest.getBlockState();
        if (state.hasProperty(ChestBlock.TYPE) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE
                && state.hasProperty(ChestBlock.FACING)) {
            Direction dir = ChestBlock.getConnectedDirection(state);
            int nx = pos.getX() + dir.getStepX(), ny = pos.getY() + dir.getStepY(), nz = pos.getZ() + dir.getStepZ();
            neighborKey = StaticBlockEntitySectionBatch.packSectionKey(nx >> 4, ny >> 4, nz >> 4);
            hasNeighbor = neighborKey != selfKey;
        }
        INSTANCE.pendingEvents.add(new PendingEvent(chest, selfKey, neighborKey, hasNeighbor));
    }

    public static void onSimpleBeEvent(BlockEntity be) {
        if (!ENABLED || be == null) return;
        Level level = be.getLevel();
        if (level == null || !level.isClientSide()) return;
        BlockPos pos = be.getBlockPos();
        long selfKey = StaticBlockEntitySectionBatch.packSectionKey(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        INSTANCE.pendingEvents.add(new PendingEvent(be, selfKey, 0L, false));
    }

    public void beginExtract(Level level, float partialTick, boolean destructionActive) {
        this.pendingVerifyCount = 0;
        GpuEntityManager mgr = GpuEntityManager.getInstance();
        StaticBlockEntityCache cache = StaticBlockEntityCache.getInstance();
        if (!ENABLED || level == null || !Dx12Config.getInstance().isStaticBeCache()
                || !GpuEntityConfig.shouldUseGpuEntities() || !mgr.isInFrame()) {
            this.frameActive = false;
            return;
        }
        this.frameEpoch = mgr.getCacheEpoch();
        this.frameSerial = mgr.getFrameSerial();
        cache.syncFrameAndEpoch(this.frameSerial, this.frameEpoch);
        this.frameStoreEpoch = cache.getStoreEpoch();
        this.frameXmas = cache.getFrameXmasFlag();
        this.framePartialTick = partialTick;
        this.frameDestructionActive = destructionActive;
        this.frameFastLight = BlockEntityLightCache.isFastSectionGenUsable(level);
        this.frameLightCounter = BlockEntityLightCache.getCounter();
        this.frameLightFloor = BlockEntityLightCache.getFloor();
        this.frameActive = true;
        drainQueues(cache);
    }

    private void drainQueues(StaticBlockEntityCache cache) {
        Long ck;
        while ((ck = this.pendingDirtyChunks.poll()) != null) {
            long ckv = ck;
            cache.invalidateSectionSkipForChunk((int) (ckv >>> 32), (int) ckv);
        }
        Long sk;
        while ((sk = this.pendingDirtySections.poll()) != null) {
            StaticBlockEntitySectionBatch b = cache.getSectionBatch(sk);
            if (b != null) b.skipState.invalidate();
        }
        PendingEvent ev;
        while ((ev = this.pendingEvents.poll()) != null) {
            if (this.activeDynamicSet.add(ev.be)) {
                this.activeDynamics.add(new ActiveDynamic(ev.be, ev.selfKey, ev.neighborKey, ev.hasNeighbor, this.frameSerial));
            } else {
                for (int i = 0, n = this.activeDynamics.size(); i < n; i++) {
                    ActiveDynamic ad = this.activeDynamics.get(i);
                    if (ad.be == ev.be) {
                        ad.selfSectionKey = ev.selfKey;
                        ad.neighborSectionKey = ev.neighborKey;
                        ad.hasNeighbor = ev.hasNeighbor;
                        ad.lastEventFrame = this.frameSerial;
                        break;
                    }
                }
            }
            invalidatePair(cache, ev.selfKey, ev.neighborKey, ev.hasNeighbor);
        }
        if (!this.activeDynamicSections.isEmpty()) this.activeDynamicSections.clear();
        for (int i = this.activeDynamics.size() - 1; i >= 0; i--) {
            ActiveDynamic ad = this.activeDynamics.get(i);
            if (StaticBeSectionVerify.isDynamicClearable(ad.be.isRemoved(), isBeIdleNow(ad.be), this.frameSerial, ad.lastEventFrame)) {
                this.activeDynamicSet.remove(ad.be);
                int last = this.activeDynamics.size() - 1;
                if (i != last) this.activeDynamics.set(i, this.activeDynamics.get(last));
                this.activeDynamics.remove(last);
                invalidatePair(cache, ad.selfSectionKey, ad.neighborSectionKey, ad.hasNeighbor);
            } else {
                this.activeDynamicSections.add(ad.selfSectionKey);
                if (ad.hasNeighbor) this.activeDynamicSections.add(ad.neighborSectionKey);
            }
        }
    }

    private static void invalidatePair(StaticBlockEntityCache cache, long selfKey, long neighborKey, boolean hasNeighbor) {
        StaticBlockEntitySectionBatch b = cache.getSectionBatch(selfKey);
        if (b != null) b.skipState.invalidate();
        if (hasNeighbor) {
            StaticBlockEntitySectionBatch nb = cache.getSectionBatch(neighborKey);
            if (nb != null) nb.skipState.invalidate();
        }
    }

    private static boolean isBeIdleNow(BlockEntity be) {
        if (be instanceof ChestBlockEntity c) {
            return c.getOpenNess(0.0f) == 0.0f && c.getOpenNess(1.0f) == 0.0f;
        }
        if (be instanceof EnderChestBlockEntity ec) {
            return ec.getOpenNess(0.0f) == 0.0f && ec.getOpenNess(1.0f) == 0.0f;
        }
        if (be instanceof ShulkerBoxBlockEntity s) {
            return s.isClosed() && s.getProgress(0.0f) == 0.0f && s.getProgress(1.0f) == 0.0f;
        }
        if (be instanceof BellBlockEntity b) return !b.shaking;
        return true;
    }

    public List<BlockEntity> filterSectionBlockEntities(List<BlockEntity> list) {
        if (!this.frameActive || list == null || list.isEmpty()) return list;
        BlockPos p0 = list.get(0).getBlockPos();
        long secKey = StaticBlockEntitySectionBatch.packSectionKey(p0.getX() >> 4, p0.getY() >> 4, p0.getZ() >> 4);
        boolean secDynamic = !this.activeDynamicSections.isEmpty() && this.activeDynamicSections.contains(secKey);
        StaticBlockEntitySectionBatch batch = StaticBlockEntityCache.getInstance().getSectionBatch(secKey);
        if (batch != null) {
            StaticBeSectionVerify.SectionState st = batch.skipState;
            if (StaticBeSectionVerify.canSkipSection(st, batch.uploadedNative, batch.dirty, list, list.size(),
                    this.frameEpoch, this.frameStoreEpoch, this.frameXmas, this.frameDestructionActive, secDynamic)
                    && StaticBeSectionVerify.isLightValid(st, this.frameLightCounter, this.frameLightFloor,
                        this.frameFastLight, BlockEntityLightCache::getGenerationByKey)) {
                this.statSectionSkips++;
                int nonStatic = st.nonStaticBes != null ? st.nonStaticBes.size() : 0;
                this.statSkippedBes += Math.max(0, list.size() - nonStatic);
                return nonStatic == 0 ? Collections.emptyList() : st.nonStaticBes;
            }
        }
        this.statSectionMisses++;
        if (!this.frameDestructionActive && !secDynamic) {
            PendingVerify pv;
            if (this.pendingVerifyCount < this.pendingVerifies.size()) {
                pv = this.pendingVerifies.get(this.pendingVerifyCount);
            } else {
                pv = new PendingVerify();
                this.pendingVerifies.add(pv);
            }
            pv.secKey = secKey;
            pv.list = list;
            this.pendingVerifyCount++;
        }
        return list;
    }

    public void endExtract() {
        if (!this.frameActive || this.pendingVerifyCount == 0) {
            this.pendingVerifyCount = 0;
            return;
        }
        StaticBlockEntityCache cache = StaticBlockEntityCache.getInstance();
        int count = this.pendingVerifyCount;
        this.pendingVerifyCount = 0;
        for (int i = 0; i < count; i++) {
            PendingVerify pv = this.pendingVerifies.get(i);
            if (StaticBeSectionVerify.verifySection(cache, pv.secKey, pv.list,
                    this.frameEpoch, this.frameStoreEpoch, this.frameXmas, this.framePartialTick,
                    this.frameFastLight, this.frameLightCounter, this.frameLightFloor)) {
                this.statVerifiedSections++;
            }
            pv.list = null;
        }
    }

    void appendStats(Map<String, Object> m) {
        m.put("sectionSkipEnabled", ENABLED);
        m.put("sectionSkips", this.statSectionSkips);
        m.put("sectionMisses", this.statSectionMisses);
        m.put("skippedBes", this.statSkippedBes);
        m.put("activeDynamicBes", this.activeDynamics.size());
        m.put("verifiedSections", this.statVerifiedSections);
    }

    void clear() {
        this.pendingDirtySections.clear();
        this.pendingDirtyChunks.clear();
        this.pendingEvents.clear();
        this.activeDynamics.clear();
        this.activeDynamicSet.clear();
        this.activeDynamicSections.clear();
        this.pendingVerifyCount = 0;
    }
}
