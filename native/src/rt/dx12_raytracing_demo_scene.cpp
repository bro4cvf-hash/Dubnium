// P67 可见光追演示几何构建。

#include "dx12_raytracing_internal.h"

namespace dx12mc {

DxrDemoState gDxrDemo;

void DemoScene::tri(const float (&a)[3], const float (&b)[3], const float (&c)[3],
                    const float (&n)[3], const float (&col)[3], float checker) {
    if (triCount >= kDemoMaxTris) return;
    verts.insert(verts.end(), { a[0], a[1], a[2], b[0], b[1], b[2], c[0], c[1], c[2] });
    triColor.insert(triColor.end(), { col[0], col[1], col[2], checker });
    triNormal.insert(triNormal.end(), { n[0], n[1], n[2], 0.0f });
    ++triCount;
}

void DemoScene::quad(const float (&a)[3], const float (&b)[3], const float (&c)[3],
                     const float (&d)[3], const float (&n)[3], const float (&col)[3],
                     float checker) {
    tri(a, b, c, n, col, checker);
    tri(a, c, d, n, col, checker);
}

void DemoScene::box(float cx, float cy, float cz, float h, const float (&col)[3]) {
    const float x0 = cx - h, x1 = cx + h;
    const float y0 = cy - h, y1 = cy + h;
    const float z0 = cz - h, z1 = cz + h;
    const float up[3] = { 0.0f, 1.0f, 0.0f };
    const float fz[3] = { 0.0f, 0.0f, 1.0f };
    const float bz[3] = { 0.0f, 0.0f, -1.0f };
    const float px[3] = { 1.0f, 0.0f, 0.0f };
    const float nx[3] = { -1.0f, 0.0f, 0.0f };
    quad({x0, y1, z1}, {x1, y1, z1}, {x1, y1, z0}, {x0, y1, z0}, up, col, 0.0f);
    quad({x0, y0, z1}, {x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1}, fz, col, 0.0f);
    quad({x1, y0, z0}, {x0, y0, z0}, {x0, y1, z0}, {x1, y1, z0}, bz, col, 0.0f);
    quad({x1, y0, z1}, {x1, y0, z0}, {x1, y1, z0}, {x1, y1, z1}, px, col, 0.0f);
    quad({x0, y0, z0}, {x0, y0, z1}, {x0, y1, z1}, {x0, y1, z0}, nx, col, 0.0f);
}

void buildDxrDemoScene(DemoScene& s) {
    const float up[3] = { 0.0f, 1.0f, 0.0f };
    const float floorCol[3] = { 0.8f, 0.8f, 0.8f };
    // 棋盘地面
    s.quad({-8.0f, 0.0f, -8.0f}, {8.0f, 0.0f, -8.0f},
           {8.0f, 0.0f, 8.0f}, {-8.0f, 0.0f, 8.0f}, up, floorCol, 1.0f);

    const float backCol[3] = { 0.62f, 0.66f, 0.74f };
    const float backN[3] = { 0.0f, 0.0f, -1.0f };
    s.quad({-8.0f, 0.0f, 7.0f}, {8.0f, 0.0f, 7.0f},
           {8.0f, 6.0f, 7.0f}, {-8.0f, 6.0f, 7.0f}, backN, backCol, 0.0f);

    const float leftCol[3] = { 0.70f, 0.55f, 0.48f };
    const float leftN[3] = { 1.0f, 0.0f, 0.0f };
    s.quad({-8.0f, 0.0f, -8.0f}, {-8.0f, 0.0f, 7.0f},
           {-8.0f, 6.0f, 7.0f}, {-8.0f, 6.0f, -8.0f}, leftN, leftCol, 0.0f);

    const float red[3] = { 0.86f, 0.24f, 0.20f };
    const float green[3] = { 0.22f, 0.74f, 0.34f };
    const float blue[3] = { 0.22f, 0.44f, 0.90f };
    s.box(-2.2f, 0.6f, 0.0f, 0.6f, red);
    s.box(0.6f, 0.9f, 1.2f, 0.9f, green);
    s.box(2.8f, 0.45f, -1.5f, 0.45f, blue);
}

}  // namespace dx12mc
