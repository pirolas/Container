package studio.mpcperformance.core.layout

/** Normalized rectangle, origin top-left, y down. */
data class NRect(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w: Float get() = r - l
    val h: Float get() = b - t
    val cx: Float get() = (l + r) / 2
    val cy: Float get() = (t + b) / 2

    companion object {
        val FULL = NRect(0f, 0f, 1f, 1f)
        fun centered(cx: Float, cy: Float, w: Float, h: Float) = NRect(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }
}

enum class Source { CAMERA, MPC }

enum class LayoutPreset(val label: String) {
    CAMERA_WITH_MPC_PIP("Camera + display MPC"),
    MPC_WITH_CAMERA_PIP("Display MPC + camera"),
    SPLIT_TOP_BOTTOM("Diviso orizzontale"),
    SPLIT_LEFT_RIGHT("Diviso verticale"),
    CAMERA_ONLY("Solo camera"),
    MPC_ONLY("Solo display MPC"),
}

enum class OutputAspect(val w: Int, val h: Int, val label: String) {
    PORTRAIT_9_16(9, 16, "9:16"), LANDSCAPE_16_9(16, 9, "16:9"), SQUARE_1_1(1, 1, "1:1");
    val ratio: Float get() = w.toFloat() / h
}

/** Overlay placement: centre and width as fractions of the output; height follows the content aspect. */
data class PipState(val cx: Float, val cy: Float, val width: Float)

data class Layer(
    val source: Source,
    /** Destination in output-normalized coordinates. */
    val dest: NRect,
    /** Sub-rectangle of the upright source that is visible (already aspect-matched to [dest]). */
    val src: NRect,
    val isPip: Boolean,
)

/**
 * Complete, immutable description of what is drawn — the renderer reads the latest instance each frame,
 * so the preview and the recording always show the same composition.
 */
data class Composition(
    val preset: LayoutPreset = LayoutPreset.CAMERA_WITH_MPC_PIP,
    val aspect: OutputAspect = OutputAspect.PORTRAIT_9_16,
    val mpcPip: PipState = PipState(0.70f, 0.20f, 0.52f),
    val cameraPip: PipState = PipState(0.78f, 0.80f, 0.36f),
    /** Crop of each source in upright normalized coordinates. */
    val mpcCrop: NRect = NRect.FULL,
    val cameraCrop: NRect = NRect.FULL,
    val splitRatio: Float = 0.5f,
    /** Split layouts: false = camera first (top/left). */
    val splitSwap: Boolean = false,
    val pipCornerFraction: Float = 0.025f,
    val pipBorderFraction: Float = 0.004f,
) {
    /**
     * Layers bottom → top for an output of [outW]×[outH] px, given the upright pixel sizes of the
     * sources (0 when a source is absent).
     */
    fun layers(outW: Int, outH: Int, camW: Int, camH: Int, mpcW: Int, mpcH: Int): List<Layer> {
        val out = ArrayList<Layer>(2)
        val outAspect = outW.toFloat() / outH
        fun full(s: Source, crop: NRect, sw: Int, sh: Int) = Layer(s, NRect.FULL, cover(crop, sw, sh, outAspect), false)
        fun pip(s: Source, p: PipState, crop: NRect, sw: Int, sh: Int): Layer {
            val dest = pipDest(p, crop, sw, sh, outW, outH)
            return Layer(s, dest, crop, true)
        }
        val hasCam = camW > 0 && camH > 0
        val hasMpc = mpcW > 0 && mpcH > 0
        when (preset) {
            LayoutPreset.CAMERA_WITH_MPC_PIP -> {
                if (hasCam) out += full(Source.CAMERA, cameraCrop, camW, camH)
                if (hasMpc) out += pip(Source.MPC, mpcPip, mpcCrop, mpcW, mpcH)
            }
            LayoutPreset.MPC_WITH_CAMERA_PIP -> {
                if (hasMpc) {
                    // The display is shown whole (letterboxed); pinch on it to crop/zoom.
                    val (src, dest) = contain(mpcCrop, mpcW, mpcH, outAspect)
                    out += Layer(Source.MPC, dest, src, false)
                }
                if (hasCam) out += pip(Source.CAMERA, cameraPip, cameraCrop, camW, camH)
            }
            LayoutPreset.SPLIT_TOP_BOTTOM, LayoutPreset.SPLIT_LEFT_RIGHT -> {
                val vertical = preset == LayoutPreset.SPLIT_TOP_BOTTOM
                val r = splitRatio.coerceIn(0.2f, 0.8f)
                val a = if (vertical) NRect(0f, 0f, 1f, r) else NRect(0f, 0f, r, 1f)
                val b = if (vertical) NRect(0f, r, 1f, 1f) else NRect(r, 0f, 1f, 1f)
                val (camRect, mpcRect) = if (!splitSwap) a to b else b to a
                if (hasCam) out += Layer(Source.CAMERA, camRect, cover(cameraCrop, camW, camH, camRect.w * outW / (camRect.h * outH)), false)
                if (hasMpc) out += Layer(Source.MPC, mpcRect, cover(mpcCrop, mpcW, mpcH, mpcRect.w * outW / (mpcRect.h * outH)), false)
            }
            LayoutPreset.CAMERA_ONLY -> if (hasCam) out += full(Source.CAMERA, cameraCrop, camW, camH)
            LayoutPreset.MPC_ONLY -> if (hasMpc) {
                val (src, dest) = contain(mpcCrop, mpcW, mpcH, outAspect)
                out += Layer(Source.MPC, dest, src, false)
            }
        }
        return out
    }

    val usesCamera: Boolean get() = preset != LayoutPreset.MPC_ONLY
    val usesMpc: Boolean get() = preset != LayoutPreset.CAMERA_ONLY

    companion object {
        /** Largest sub-rect of [crop] with the destination aspect, centred (aspect-fill). */
        fun cover(crop: NRect, srcW: Int, srcH: Int, destAspect: Float): NRect {
            val cw = crop.w * srcW; val ch = crop.h * srcH
            if (cw <= 0f || ch <= 0f) return crop
            val a = cw / ch
            return if (a > destAspect) { // too wide: trim sides
                val nw = crop.h * srcH * destAspect / srcW
                NRect.centered(crop.cx, crop.cy, nw, crop.h)
            } else {
                val nh = crop.w * srcW / destAspect / srcH
                NRect.centered(crop.cx, crop.cy, crop.w, nh)
            }
        }

        /** Whole crop visible, letterboxed in the output (aspect-fit): returns (src, dest). */
        fun contain(crop: NRect, srcW: Int, srcH: Int, outAspect: Float): Pair<NRect, NRect> {
            val a = crop.w * srcW / (crop.h * srcH)
            val dest = if (a > outAspect) NRect.centered(0.5f, 0.5f, 1f, outAspect / a) else NRect.centered(0.5f, 0.5f, a / outAspect, 1f)
            return crop to dest
        }

        fun pipDest(p: PipState, crop: NRect, srcW: Int, srcH: Int, outW: Int, outH: Int): NRect {
            val contentAspect = crop.w * srcW / (crop.h * srcH)
            val w = p.width.coerceIn(0.1f, 1f)
            val h = (w * outW / contentAspect / outH).coerceAtMost(1f)
            val ww = if (h >= 1f) contentAspect * outH / outW else w
            val cx = p.cx.coerceIn(ww / 2, 1 - ww / 2)
            val cy = p.cy.coerceIn(h / 2, 1 - h / 2)
            return NRect.centered(cx, cy, ww, h)
        }

        /** Applies a pinch/drag on a crop: [scale] > 1 zooms in, pan in crop-normalized units. */
        fun adjustCrop(c: NRect, scale: Float, panX: Float, panY: Float): NRect {
            val w = (c.w / scale).coerceIn(0.1f, 1f)
            val h = (c.h / scale).coerceIn(0.1f, 1f)
            val cx = (c.cx - panX * c.w).coerceIn(w / 2, 1 - w / 2)
            val cy = (c.cy - panY * c.h).coerceIn(h / 2, 1 - h / 2)
            return NRect.centered(cx, cy, w, h)
        }
    }
}
