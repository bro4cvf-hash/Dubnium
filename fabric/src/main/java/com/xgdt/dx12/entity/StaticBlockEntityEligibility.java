package com.xgdt.dx12.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer;
import net.minecraft.client.renderer.blockentity.state.BellRenderState;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.blockentity.state.LecternRenderState;
import net.minecraft.client.renderer.blockentity.state.ShulkerBoxRenderState;
import net.minecraft.client.renderer.blockentity.state.SkullBlockRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractSkullBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.SkullBlock;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SkullBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.joml.Matrix4f;

/**
 * Eligibility checks, pending capture record, and submit-time pose transforms for
 * {@link StaticBlockEntityCache}.
 */
final class StaticBlockEntityEligibility {
    static final class PendingCapture {
        long posKey;
        int wx;
        int wy;
        int wz;
        Object blockState;
        int lightPacked;
        boolean xmasFlag;
        int epoch;
        long frameSerial;
        int modelTypeTag;
        float camOx;
        float camOy;
        float camOz;
        float poseTx;
        float poseTy;
        float poseTz;
        float poseM00;
        float poseM02;
        float poseM20;
        float poseM22;
        Object neighborChest;
        Object neighborState;
        long selfSectionKey;
        long neighborSectionKey;
        int selfLightGen;
        int neighborLightGen;
        Object blockEntity;
    }

    static final class ResolvedMeta {
        int modelTypeTag;
        int lightPacked;
        boolean xmasFlag;
        Object neighborChest;
        Object neighborState;
        long selfSectionKey;
        long neighborSectionKey;
        int selfLightGen;
        int neighborLightGen;
    }

    private static final long XMAS_CACHE_INTERVAL_MS = 5000L;
    private static long lastXmasCheckMs = 0L;
    private static boolean cachedXmasFlag = false;

    static boolean cachedXmasTextures() {
        long now = System.currentTimeMillis();
        if (lastXmasCheckMs == 0L || (now - lastXmasCheckMs) >= XMAS_CACHE_INTERVAL_MS) {
            cachedXmasFlag = ChestRenderer.xmasTextures();
            lastXmasCheckMs = now;
        }
        return cachedXmasFlag;
    }

    private StaticBlockEntityEligibility() {}

    static boolean resolveModelTypeAndLight(
            BlockEntity blockEntity,
            Level level,
            BlockPos pos,
            BlockState state,
            float partialTick,
            boolean fastLightUsable,
            BlockPos.MutableBlockPos scratchPos,
            ResolvedMeta out) {
        int lightPacked = BlockEntityLightCache.getLightCoordsCached(level, pos);
        long selfSec = BlockEntityLightCache.packSection(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        int selfGen = fastLightUsable ? BlockEntityLightCache.getGenerationByKey(selfSec) : 0;
        boolean xmasFlag = false;
        Object neighborChest = null;
        Object neighborState = null;
        long neighborSec = 0L;
        int neighborGen = 0;
        int modelTypeTag;
        if (blockEntity instanceof ChestBlockEntity chest) {
            if (!state.hasProperty(ChestBlock.TYPE) || !state.hasProperty(ChestBlock.FACING)) {
                return false;
            }
            ChestType chestType = state.getValue(ChestBlock.TYPE);
            if (chestType == ChestType.SINGLE) {
                if (!StaticBlockEntityCache.isChestEligible(true, chest.getOpenNess(partialTick))) {
                    return false;
                }
            } else {
                Direction connected = ChestBlock.getConnectedDirection(state);
                scratchPos.setWithOffset(pos, connected);
                BlockEntity neighborBe = level.getBlockEntity(scratchPos);
                if (!(neighborBe instanceof ChestBlockEntity neighborChestBe)) {
                    return false;
                }
                BlockState nState = neighborChestBe.getBlockState();
                if (!nState.is(state.getBlock())
                        || !nState.hasProperty(ChestBlock.TYPE)
                        || !nState.hasProperty(ChestBlock.FACING)
                        || nState.getValue(ChestBlock.FACING) != state.getValue(ChestBlock.FACING)
                        || nState.getValue(ChestBlock.TYPE) != chestType.getOpposite()
                        || !StaticBlockEntityCache.isDoubleChestEligible(
                            chest.getOpenNess(partialTick), neighborChestBe.getOpenNess(partialTick))) {
                    return false;
                }
                // Matches BrightnessCombiner.acceptDouble(first, second) -> LightCoordsUtil.max(lightA, lightB).
                lightPacked = LightCoordsUtil.max(lightPacked, BlockEntityLightCache.getLightCoordsCached(level, scratchPos));
                neighborChest = neighborChestBe;
                neighborState = nState;
                neighborSec = BlockEntityLightCache.packSection(scratchPos.getX() >> 4, scratchPos.getY() >> 4, scratchPos.getZ() >> 4);
                neighborGen = fastLightUsable ? BlockEntityLightCache.getGenerationByKey(neighborSec) : 0;
            }
            modelTypeTag = StaticBlockEntityCache.TAG_CHEST;
            xmasFlag = cachedXmasTextures();
        } else {
            modelTypeTag = getEligibleModelTypeTag(blockEntity, state, partialTick);
            if (modelTypeTag == StaticBlockEntityCache.TAG_NONE) {
                return false;
            }
        }
        out.modelTypeTag = modelTypeTag;
        out.lightPacked = lightPacked;
        out.xmasFlag = xmasFlag;
        out.neighborChest = neighborChest;
        out.neighborState = neighborState;
        out.selfSectionKey = selfSec;
        out.neighborSectionKey = neighborSec;
        out.selfLightGen = selfGen;
        out.neighborLightGen = neighborGen;
        return true;
    }

    static boolean validateFastHit(
            BlockEntity be,
            BlockState state,
            StaticBlockEntityCache.CachedEntry entry,
            float partialTick) {
        if (entry.modelTypeTag == StaticBlockEntityCache.TAG_CHEST) {
            if (be instanceof ChestBlockEntity chest) {
                if (chest.getOpenNess(partialTick) != 0.0f) return false;
                if (entry.neighborChest != null) {
                    ChestBlockEntity n = (ChestBlockEntity) entry.neighborChest;
                    return !n.isRemoved() && n.getBlockState() == entry.neighborState
                        && n.getOpenNess(partialTick) == 0.0f;
                }
                return true;
            }
            if (be instanceof EnderChestBlockEntity ec) {
                return ec.getOpenNess(partialTick) == 0.0f;
            }
            return false;
        }
        if (entry.modelTypeTag == StaticBlockEntityCache.TAG_SHULKER) {
            return be instanceof ShulkerBoxBlockEntity s && s.isClosed() && s.getProgress(partialTick) == 0.0f;
        }
        return getEligibleModelTypeTag(be, state, partialTick) == entry.modelTypeTag;
    }

    static int getEligibleModelTypeTag(
            BlockEntity blockEntity,
            BlockState state,
            float partialTick) {
        if (blockEntity instanceof ChestBlockEntity chest) {
            if (!state.hasProperty(ChestBlock.TYPE)) {
                return StaticBlockEntityCache.TAG_NONE;
            }
            boolean isSingle = state.getValue(ChestBlock.TYPE) == ChestType.SINGLE;
            return StaticBlockEntityCache.isChestEligible(isSingle, chest.getOpenNess(partialTick))
                ? StaticBlockEntityCache.TAG_CHEST
                : StaticBlockEntityCache.TAG_NONE;
        }
        if (blockEntity instanceof EnderChestBlockEntity enderChest) {
            return StaticBlockEntityCache.isChestEligible(true, enderChest.getOpenNess(partialTick))
                ? StaticBlockEntityCache.TAG_CHEST
                : StaticBlockEntityCache.TAG_NONE;
        }
        if (blockEntity instanceof ShulkerBoxBlockEntity shulker) {
            return StaticBlockEntityCache.isShulkerEligible(shulker.isClosed(), shulker.getProgress(partialTick))
                ? StaticBlockEntityCache.TAG_SHULKER
                : StaticBlockEntityCache.TAG_NONE;
        }
        if (blockEntity instanceof BellBlockEntity bell) {
            return StaticBlockEntityCache.isBellEligible(bell.shaking)
                ? StaticBlockEntityCache.TAG_BELL
                : StaticBlockEntityCache.TAG_NONE;
        }
        if (blockEntity instanceof LecternBlockEntity lectern) {
            return StaticBlockEntityCache.isLecternEligible(lectern.hasBook())
                ? StaticBlockEntityCache.TAG_LECTERN
                : StaticBlockEntityCache.TAG_NONE;
        }
        if (blockEntity instanceof SkullBlockEntity skull
                && state.getBlock() instanceof AbstractSkullBlock skullBlock) {
            boolean isPlayerSkull = skullBlock.getType() == SkullBlock.Types.PLAYER;
            boolean isPowered = state.hasProperty(SkullBlock.POWERED) && state.getValue(SkullBlock.POWERED);
            return StaticBlockEntityCache.isSkullEligible(
                    isPlayerSkull, isPowered, skull.getAnimation(0.0f), skull.getAnimation(1.0f))
                ? StaticBlockEntityCache.TAG_SKULL
                : StaticBlockEntityCache.TAG_NONE;
        }
        return StaticBlockEntityCache.TAG_NONE;
    }

    static boolean computeSubmitPose(
            PendingCapture pc,
            BlockEntityRenderState state,
            PoseStack poseStack,
            Matrix4f pose) {
        pose.set(poseStack.last().pose());
        if (state instanceof ChestRenderState crs && crs.facing != null) {
            if (pc.modelTypeTag != StaticBlockEntityCache.TAG_CHEST) {
                return false;
            }
            pose.mul(ChestRenderer.modelTransformation(crs.facing).getMatrix());
            return true;
        }
        if (state instanceof ShulkerBoxRenderState srs && srs.direction != null) {
            if (pc.modelTypeTag != StaticBlockEntityCache.TAG_SHULKER) {
                return false;
            }
            pose.mul(ShulkerBoxRenderer.modelTransform(srs.direction).getMatrix());
            return true;
        }
        if (state instanceof BellRenderState) {
            return pc.modelTypeTag == StaticBlockEntityCache.TAG_BELL;
        }
        if (state instanceof LecternRenderState lrs) {
            if (pc.modelTypeTag != StaticBlockEntityCache.TAG_LECTERN || !lrs.hasBook) {
                return false;
            }
            // Mirrors LecternRenderer#submit exact PoseStack transform before submitModel(bookModel, BOOK_STATE, ...).
            pose.translate(0.5f, 1.0625f, 0.5f);
            pose.rotateY((float) Math.toRadians(-lrs.yRot));
            pose.rotateZ((float) Math.toRadians(67.5f));
            pose.translate(0.0f, -0.125f, 0.0f);
            return true;
        }
        if (state instanceof SkullBlockRenderState srs && srs.transformation != null) {
            if (pc.modelTypeTag != StaticBlockEntityCache.TAG_SKULL) {
                return false;
            }
            pose.mul(srs.transformation.getMatrix());
            return true;
        }
        return false;
    }
}
