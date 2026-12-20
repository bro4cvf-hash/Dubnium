package com.xgdt.dx12.cull;

import com.xgdt.dx12.config.Dx12Config;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.resources.model.ModelDebugName;
import net.minecraft.client.resources.model.cuboid.CuboidFace;
import net.minecraft.client.resources.model.cuboid.CuboidModelElement;
import net.minecraft.core.Direction;
import org.joml.Vector3fc;

/**
 * Culls tiny invisible Y-axis cap elements from vanilla glass pane post and iron/copper bars
 * post-ends models during cuboid baking.
 *
 * <p>MC 26.2 vanilla templates:
 * <ul>
 *   <li>{@code template_glass_pane_post.json}: {@code from=[7, 0, 7], to=[9, 16, 9]}, faces
 *       {@code down}, {@code up}.</li>
 *   <li>{@code template_bars_post_ends.json}: {@code from=[7, 0.001, 7], to=[9, 0.001, 9]} and
 *       {@code from=[7, 15.999, 7], to=[9, 15.999, 9]}, faces {@code down}, {@code up}.</li>
 * </ul>
 * Only elements with unrotated Y-axis faces matching those exact vanilla template bounds on a
 * vanilla pane/bars model are stripped; custom resource-pack geometry is left untouched.
 */
public final class PaneCapCuller {

    private static final float CAP_MIN_XZ = 7.0f;
    private static final float CAP_MAX_XZ = 9.0f;
    private static final float FULL_MIN_Y = 0.0f;
    private static final float FULL_MAX_Y = 16.0f;
    private static final float FLAT_LOW_Y_MAX = 0.01f;
    private static final float FLAT_HIGH_Y_MIN = 15.99f;

    private PaneCapCuller() {
    }

    /**
     * Pure helper checking whether a model debug name refers to a vanilla glass pane post or
     * bars post-ends model (rejects non-vanilla namespaces when a namespace separator is present).
     */
    public static boolean isVanillaPaneOrBarsModel(String debugName) {
        if (debugName == null || debugName.isEmpty()) {
            return false;
        }
        int colon = debugName.indexOf(':');
        if (colon >= 0 && !debugName.startsWith("minecraft:")) {
            return false;
        }
        return debugName.contains("glass_pane_post") || debugName.contains("bars_post_ends");
    }

    /**
     * Pure bounds check for vanilla Y-axis pane/bars cap elements (unit-testable without MC
     * bootstrap).
     */
    public static boolean isCullableCapBounds(
        float fromX,
        float fromY,
        float fromZ,
        float toX,
        float toY,
        float toZ
    ) {
        if (fromX != CAP_MIN_XZ || toX != CAP_MAX_XZ || fromZ != CAP_MIN_XZ || toZ != CAP_MAX_XZ) {
            return false;
        }
        if (fromY == FULL_MIN_Y && toY == FULL_MAX_Y) {
            return true;
        }
        return fromY == toY && (fromY <= FLAT_LOW_Y_MAX || fromY >= FLAT_HIGH_Y_MIN);
    }

    /**
     * Returns {@code true} if {@code element} is an unrotated Y-axis-only cap element matching
     * vanilla pane/bars post cap bounds.
     */
    public static boolean isCullablePaneCapElement(CuboidModelElement element) {
        if (element == null || element.rotation() != null) {
            return false;
        }
        Map<Direction, CuboidFace> faces = element.faces();
        if (faces == null || faces.isEmpty()) {
            return false;
        }
        for (Direction dir : faces.keySet()) {
            if (dir != Direction.UP && dir != Direction.DOWN) {
                return false;
            }
        }
        Vector3fc from = element.from();
        Vector3fc to = element.to();
        return isCullableCapBounds(from.x(), from.y(), from.z(), to.x(), to.y(), to.z());
    }

    /**
     * Returns {@code elements} unchanged unless pane cap culling is enabled, {@code debugName}
     * identifies a vanilla pane/bars post model, and at least one element matches.
     */
    public static List<CuboidModelElement> filterPaneCaps(
        List<CuboidModelElement> elements,
        ModelDebugName debugName
    ) {
        if (!Dx12Config.getInstance().isPaneCapCull()
            || elements == null
            || elements.isEmpty()
            || debugName == null
            || !isVanillaPaneOrBarsModel(debugName.debugName())) {
            return elements;
        }

        List<CuboidModelElement> filtered = null;
        int size = elements.size();
        for (int i = 0; i < size; i++) {
            CuboidModelElement el = elements.get(i);
            if (isCullablePaneCapElement(el)) {
                if (filtered == null) {
                    filtered = new ArrayList<>(size - 1);
                    for (int j = 0; j < i; j++) {
                        filtered.add(elements.get(j));
                    }
                }
            } else if (filtered != null) {
                filtered.add(el);
            }
        }
        return filtered != null ? filtered : elements;
    }
}
