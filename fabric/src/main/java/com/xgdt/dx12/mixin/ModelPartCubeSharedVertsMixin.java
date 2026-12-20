package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.entity.CubeModel;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Transforms 8 shared corners instead of 24 face vertices in {@link ModelPart.Cube#compile}
 * (VulkanMod port).
 *
 * <p>Gated by {@link Dx12Config#isCubeModelSharedVerts()}. The shared-corner layout is built
 * lazily from {@link #polygons} on first compile so there is zero overhead when disabled.
 */
@Mixin(ModelPart.Cube.class)
public class ModelPartCubeSharedVertsMixin {

    @Shadow
    @Final
    public ModelPart.Polygon[] polygons;

    @Unique
    private CubeModel dx12$cubeModel;

    @Inject(method = "compile", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$compileSharedVerts(
        PoseStack.Pose pose,
        VertexConsumer consumer,
        int light,
        int overlay,
        int color,
        CallbackInfo ci
    ) {
        if (!Dx12Config.getInstance().isCubeModelSharedVerts()) {
            return;
        }

        CubeModel model = this.dx12$cubeModel;
        if (model == null) {
            model = dx12$buildCubeModel(this.polygons);
            this.dx12$cubeModel = model;
        }

        if (model.cornerCount() == 0 || model.cornerCount() >= model.totalFaceVertices()) {
            return;
        }

        Matrix4f poseMatrix = pose.pose();
        CubeModel.Scratch scratch = model.acquireScratch();
        float[] tx = scratch.transformed;
        Vector3f vec = scratch.vec;

        model.transformCorners(poseMatrix, tx, vec);

        ModelPart.Polygon[] polys = this.polygons;
        for (int p = 0; p < polys.length; p++) {
            ModelPart.Polygon polygon = polys[p];
            Vector3f normal = pose.transformNormal(polygon.normal(), vec);
            float nx = normal.x();
            float ny = normal.y();
            float nz = normal.z();

            ModelPart.Vertex[] vertices = polygon.vertices();
            int baseOffset = model.polyOffset(p);
            for (int v = 0; v < vertices.length; v++) {
                ModelPart.Vertex vertex = vertices[v];
                int cb = model.cornerIndex(baseOffset + v) * 3;
                consumer.addVertex(
                    tx[cb], tx[cb + 1], tx[cb + 2],
                    color,
                    vertex.u(), vertex.v(),
                    overlay, light,
                    nx, ny, nz
                );
            }
        }

        ci.cancel();
    }

    @Unique
    private static CubeModel dx12$buildCubeModel(ModelPart.Polygon[] polys) {
        int[] offsets = new int[polys.length + 1];
        int total = 0;
        for (int p = 0; p < polys.length; p++) {
            offsets[p] = total;
            total += polys[p].vertices().length;
        }
        offsets[polys.length] = total;

        float[] positions = new float[total * 3];
        int idx = 0;
        for (ModelPart.Polygon polygon : polys) {
            for (ModelPart.Vertex vertex : polygon.vertices()) {
                positions[idx++] = vertex.worldX();
                positions[idx++] = vertex.worldY();
                positions[idx++] = vertex.worldZ();
            }
        }

        return CubeModel.fromFaceVertices(positions, offsets);
    }
}
