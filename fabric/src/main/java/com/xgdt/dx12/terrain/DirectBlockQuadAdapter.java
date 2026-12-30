package com.xgdt.dx12.terrain;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.xgdt.dx12.texture.mixinhelp.AtlasAnimVisibility;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.BakedQuad.MaterialInfo;
import org.joml.Vector3fc;

/**
 * Quad emission helper for {@link DirectTerrainMesher.DirectBlockQuadOutput}.
 */
final class DirectBlockQuadAdapter {
    private DirectBlockQuadAdapter() {}

    static void put(
            DirectTerrainMesher.DirectSectionBuilder builder,
            boolean forceSolid,
            float x, float y, float z,
            BakedQuad quad, QuadInstance instance) {
        if (builder.isOverflowOrInvalid()) {
            return;
        }
        MaterialInfo mat = quad.materialInfo();
        ChunkSectionLayer layer = mat.layer();
        boolean translucent = !forceSolid && layer == ChunkSectionLayer.TRANSLUCENT;
        boolean cutout = !forceSolid && layer == ChunkSectionLayer.CUTOUT;
        TextureAtlasSprite sprite = mat.sprite();
        boolean animated = sprite != null && sprite.contents().isAnimated();
        if (animated) {
            AtlasAnimVisibility.markBlockSpriteBuilt(sprite.contents());
        }
        int emission = mat.lightEmission();

        Vector3fc p0 = quad.position0();
        Vector3fc p1 = quad.position1();
        Vector3fc p2 = quad.position2();
        Vector3fc p3 = quad.position3();

        long uv0 = quad.packedUV0();
        long uv1 = quad.packedUV1();
        long uv2 = quad.packedUV2();
        long uv3 = quad.packedUV3();

        int bucket = DirectTerrainPackMath.directionToBucket(quad.direction());

        builder.pushQuad(
                p0.x() + x, p0.y() + y, p0.z() + z,
                p1.x() + x, p1.y() + y, p1.z() + z,
                p2.x() + x, p2.y() + y, p2.z() + z,
                p3.x() + x, p3.y() + y, p3.z() + z,
                DirectTerrainPackMath.argbToAbgr(instance.getColor(0)),
                DirectTerrainPackMath.argbToAbgr(instance.getColor(1)),
                DirectTerrainPackMath.argbToAbgr(instance.getColor(2)),
                DirectTerrainPackMath.argbToAbgr(instance.getColor(3)),
                UVPair.unpackU(uv0), UVPair.unpackV(uv0),
                UVPair.unpackU(uv1), UVPair.unpackV(uv1),
                UVPair.unpackU(uv2), UVPair.unpackV(uv2),
                UVPair.unpackU(uv3), UVPair.unpackV(uv3),
                instance.getLightCoordsWithEmission(0, emission),
                instance.getLightCoordsWithEmission(1, emission),
                instance.getLightCoordsWithEmission(2, emission),
                instance.getLightCoordsWithEmission(3, emission),
                bucket,
                cutout,
                translucent,
                animated);
    }
}
