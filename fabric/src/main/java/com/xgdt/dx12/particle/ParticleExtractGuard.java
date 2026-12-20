package com.xgdt.dx12.particle;

import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.joml.Quaternionf;

/**
 * Classifies {@link SingleQuadParticle} subclasses once per class using {@link ClassValue}
 * to determine whether the direct fast-extract mixin can safely bypass vanilla {@code extract}.
 *
 * <p>A subclass is considered safe only if neither it nor any intermediate superclass between it
 * and {@link SingleQuadParticle} overrides any of:
 * <ul>
 *   <li>{@code extract(QuadParticleRenderState, Camera, float)}</li>
 *   <li>{@code extractRotatedQuad(QuadParticleRenderState, Camera, Quaternionf, float)}</li>
 *   <li>{@code extractRotatedQuad(QuadParticleRenderState, Quaternionf, float, float, float, float)}</li>
 * </ul>
 * Any reflection failure conservatively falls back to vanilla {@code extract}.
 */
public final class ParticleExtractGuard {

    /**
     * Method name + parameter types tuple for override checks.
     */
    public static final class MethodSig {
        final String name;
        final Class<?>[] params;

        public MethodSig(String name, Class<?>... params) {
            this.name = name;
            this.params = params;
        }
    }

    private ParticleExtractGuard() {}

    /**
     * Returns {@code true} if {@code concreteClass} (or any superclass strictly below
     * {@code baseClass}) declares any method matching {@code signatures}.
     *
     * <p>Conservative: returns {@code true} on null inputs, non-subclasses, or any reflection error.
     */
    public static boolean hasOverride(Class<?> concreteClass, Class<?> baseClass, MethodSig... signatures) {
        if (concreteClass == null || baseClass == null || signatures == null) {
            return true;
        }
        if (!baseClass.isAssignableFrom(concreteClass)) {
            return true;
        }
        for (Class<?> c = concreteClass; c != null && c != baseClass; c = c.getSuperclass()) {
            for (MethodSig sig : signatures) {
                try {
                    c.getDeclaredMethod(sig.name, sig.params);
                    return true;
                } catch (NoSuchMethodException ignored) {
                    // Not declared at this class level; continue checking.
                } catch (Throwable t) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns {@code true} if the given {@link SingleQuadParticle} concrete subclass does not
     * override {@code extract} or either {@code extractRotatedQuad} overload.
     *
     * <p>Cached per class via {@link ClassValue}. Any failure returns {@code false}.
     */
    public static boolean isSafe(Class<?> particleClass) {
        if (particleClass == null) {
            return false;
        }
        try {
            return SingleQuadCache.isSafe(particleClass);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Lazy holder so pure unit tests calling {@link #hasOverride} never trigger Minecraft
     * class loading.
     */
    private static final class SingleQuadCache {
        private static final MethodSig[] GUARDED_SIGNATURES = new MethodSig[] {
            new MethodSig("extract", QuadParticleRenderState.class, Camera.class, float.class),
            new MethodSig("extractRotatedQuad", QuadParticleRenderState.class, Camera.class, Quaternionf.class, float.class),
            new MethodSig("extractRotatedQuad", QuadParticleRenderState.class, Quaternionf.class, float.class, float.class, float.class, float.class),
        };

        private static final ClassValue<Boolean> SAFE_CACHE = new ClassValue<>() {
            @Override
            protected Boolean computeValue(Class<?> type) {
                try {
                    return !hasOverride(type, SingleQuadParticle.class, GUARDED_SIGNATURES);
                } catch (Throwable t) {
                    return Boolean.FALSE;
                }
            }
        };

        static boolean isSafe(Class<?> particleClass) {
            return SAFE_CACHE.get(particleClass);
        }
    }
}
