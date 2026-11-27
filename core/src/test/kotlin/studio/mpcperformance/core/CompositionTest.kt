package studio.mpcperformance.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.mpcperformance.core.layout.Composition
import studio.mpcperformance.core.layout.LayoutPreset
import studio.mpcperformance.core.layout.NRect
import studio.mpcperformance.core.layout.OutputAspect
import studio.mpcperformance.core.layout.Source

class CompositionTest {
    private val cam = 1080 to 1920
    private val mpc = 1280 to 800

    @Test fun pipKeepsContentAspectAndStaysInside() {
        val c = Composition(preset = LayoutPreset.CAMERA_WITH_MPC_PIP, aspect = OutputAspect.PORTRAIT_9_16)
        val l = c.layers(1080, 1920, cam.first, cam.second, mpc.first, mpc.second)
        assertEquals(listOf(Source.CAMERA, Source.MPC), l.map { it.source })
        val pip = l[1].dest
        val pxAspect = pip.w * 1080 / (pip.h * 1920)
        assertEquals(1.6f, pxAspect, 0.01f)
        assertTrue(pip.l >= 0f && pip.r <= 1f && pip.t >= 0f && pip.b <= 1f)
        // full-screen camera is cropped (cover) to the output aspect
        val src = l[0].src
        assertEquals(9f / 16f, src.w * cam.first / (src.h * cam.second), 0.01f)
    }

    @Test fun coverAndContain() {
        val s = Composition.cover(NRect.FULL, 1280, 800, 1f)
        assertEquals(800f / 1280f, s.w, 1e-4f); assertEquals(1f, s.h, 1e-4f)
        val (_, d) = Composition.contain(NRect.FULL, 1280, 800, 9f / 16f)
        assertEquals(1f, d.w, 1e-4f)
        assertEquals(9f / 16f / 1.6f, d.h, 1e-4f)
    }

    @Test fun splitsAndSingles() {
        for (p in LayoutPreset.entries) {
            val l = Composition(preset = p).layers(1920, 1080, 1920, 1080, 1280, 800)
            when (p) {
                LayoutPreset.CAMERA_ONLY -> assertEquals(listOf(Source.CAMERA), l.map { it.source })
                LayoutPreset.MPC_ONLY -> assertEquals(listOf(Source.MPC), l.map { it.source })
                else -> assertEquals(2, l.size)
            }
        }
        // without an MPC stream, a PIP layout degrades to camera only
        assertEquals(1, Composition().layers(1080, 1920, 1080, 1920, 0, 0).size)
    }

    @Test fun cropAdjustClamps() {
        val c = Composition.adjustCrop(NRect.FULL, 2f, 0.3f, 0f)
        assertEquals(0.5f, c.w, 1e-4f)
        assertTrue(c.l >= 0f && c.r <= 1f)
        val z = Composition.adjustCrop(c, 0.1f, 0f, 0f)
        assertEquals(1f, z.w, 1e-4f)
    }
}
