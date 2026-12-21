package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx12.entity.CubeModel;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RenderThreadFastTest {

    @BeforeEach
    void setUp() {
        RenderThreadFast.clearForTests();
    }

    @AfterEach
    void tearDown() {
        RenderThreadFast.clearForTests();
    }

    @Test
    void returnsFalseWhenUnset() {
        assertFalse(RenderThreadFast.isRenderThread());
    }

    @Test
    void returnsTrueOnlyOnBoundThread() throws InterruptedException {
        RenderThreadFast.bindRenderThread();
        assertTrue(RenderThreadFast.isRenderThread());

        AtomicBoolean otherIsRender = new AtomicBoolean(true);
        Thread worker = new Thread(() -> otherIsRender.set(RenderThreadFast.isRenderThread()));
        worker.start();
        worker.join();
        assertFalse(otherIsRender.get());
    }

    @Test
    void bindIfUnsetDoesNotOverwriteExistingBinding() throws InterruptedException {
        RenderThreadFast.bindRenderThreadIfUnset();
        assertTrue(RenderThreadFast.isRenderThread());

        AtomicBoolean otherIsRender = new AtomicBoolean(true);
        Thread worker = new Thread(() -> {
            RenderThreadFast.bindRenderThreadIfUnset();
            otherIsRender.set(RenderThreadFast.isRenderThread());
        });
        worker.start();
        worker.join();

        assertFalse(otherIsRender.get());
        assertTrue(RenderThreadFast.isRenderThread());
    }

    @Test
    void cubeModelAcquireScratchSeparatesRenderAndWorkerThreads() throws InterruptedException {
        CubeModel cube = CubeModel.fromFaceVertices(
                new float[] {
                    0f, 0f, 0f,
                    1f, 0f, 0f,
                    1f, 1f, 0f,
                    0f, 1f, 0f
                },
                new int[] {0, 4});

        RenderThreadFast.bindRenderThread();
        CubeModel.Scratch renderScratch1 = cube.acquireScratch();
        CubeModel.Scratch renderScratch2 = cube.acquireScratch();
        assertSame(renderScratch1, renderScratch2);

        AtomicReference<CubeModel.Scratch> workerScratch = new AtomicReference<>();
        Thread worker = new Thread(() -> workerScratch.set(cube.acquireScratch()));
        worker.start();
        worker.join();

        assertNotSame(renderScratch1, workerScratch.get());
    }
}
