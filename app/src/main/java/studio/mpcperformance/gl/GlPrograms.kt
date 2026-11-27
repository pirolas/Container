package studio.mpcperformance.gl

import android.opengl.GLES11Ext
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** 2D affine map (x, y) -> (a·x + c·y + tx, b·x + d·y + ty), composable, exported as a GL mat4. */
data class Affine(val a: Float = 1f, val b: Float = 0f, val c: Float = 0f, val d: Float = 1f, val tx: Float = 0f, val ty: Float = 0f) {
    /** this ∘ other: first apply [other], then this. */
    operator fun times(o: Affine) = Affine(
        a * o.a + c * o.b, b * o.a + d * o.b,
        a * o.c + c * o.d, b * o.c + d * o.d,
        a * o.tx + c * o.ty + tx, b * o.tx + d * o.ty + ty,
    )

    fun toMat4(out: FloatArray = FloatArray(16)): FloatArray {
        java.util.Arrays.fill(out, 0f)
        out[0] = a; out[1] = b; out[4] = c; out[5] = d; out[12] = tx; out[13] = ty; out[10] = 1f; out[15] = 1f
        return out
    }

    companion object {
        val IDENTITY = Affine()
        fun translate(x: Float, y: Float) = Affine(tx = x, ty = y)
        fun scale(x: Float, y: Float) = Affine(a = x, d = y)
        /** From a column-major GL 4x4 (SurfaceTexture transform) keeping the 2D affine part. */
        fun fromMat4(m: FloatArray) = Affine(m[0], m[1], m[4], m[5], m[12], m[13])

        /**
         * Maps upright normalized image coords (u right, v down) to the coords of an image that must be
         * rotated [quarterTurnsCw] clockwise to look upright (see the MPC ServerInit rotation).
         */
        fun uprightToRotated(quarterTurnsCw: Int): Affine = when (((quarterTurnsCw % 4) + 4) % 4) {
            1 -> Affine(a = 0f, b = -1f, c = 1f, d = 0f, tx = 0f, ty = 1f)   // u' = v, v' = 1-u
            2 -> Affine(a = -1f, b = 0f, c = 0f, d = -1f, tx = 1f, ty = 1f)  // u' = 1-u, v' = 1-v
            3 -> Affine(a = 0f, b = 1f, c = -1f, d = 0f, tx = 1f, ty = 0f)   // u' = 1-v, v' = u
            else -> IDENTITY
        }

        val MIRROR_U = Affine(a = -1f, tx = 1f)
        /** GL viewport-local (x right, y up) -> image (u right, v down). */
        val GL_TO_IMAGE = Affine(d = -1f, ty = 1f)
    }
}

private const val VS = """#version 300 es
in vec2 aPos;
uniform mat4 uTexMatrix;
out vec2 vUv;
void main() {
    vec2 uv = aPos * 0.5 + 0.5;
    vUv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

private const val FS_OES = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 vUv;
uniform samplerExternalOES uTex;
out vec4 o;
void main() { o = vec4(texture(uTex, vUv).rgb, 1.0); }
"""

private const val FS_LAYER = """#version 300 es
precision mediump float;
in vec2 vUv;
uniform sampler2D uTex;
uniform vec4 uRect;      // window-space x, y, w, h of the layer
uniform float uRadius;   // px
uniform float uBorder;   // px
uniform vec4 uBorderColor;
uniform float uAlpha;
out vec4 o;
void main() {
    vec4 c = texture(uTex, vUv);
    vec2 p = gl_FragCoord.xy - uRect.xy;
    vec2 h = uRect.zw * 0.5;
    float r = min(uRadius, min(h.x, h.y));
    vec2 q = abs(p - h) - (h - vec2(r));
    float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
    float inside = clamp(0.5 - d, 0.0, 1.0);
    float content = uBorder > 0.0 ? clamp(0.5 - (d + uBorder), 0.0, 1.0) : 1.0;
    vec3 col = mix(uBorderColor.rgb, c.rgb, content);
    o = vec4(col, inside * uAlpha);
}
"""

class GlProgram(vs: String, fs: String) {
    val id: Int = link(compile(GLES30.GL_VERTEX_SHADER, vs), compile(GLES30.GL_FRAGMENT_SHADER, fs))
    private val locs = HashMap<String, Int>()
    fun u(name: String): Int = locs.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
    val aPos: Int = GLES30.glGetAttribLocation(id, "aPos")

    companion object {
        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { val log = GLES30.glGetShaderInfoLog(s); GLES30.glDeleteShader(s); throw IllegalStateException("shader: $log") }
            return s
        }

        private fun link(v: Int, f: Int): Int {
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, v); GLES30.glAttachShader(p, f)
            GLES30.glLinkProgram(p)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("link: ${GLES30.glGetProgramInfoLog(p)}")
            GLES30.glDeleteShader(v); GLES30.glDeleteShader(f)
            return p
        }
    }
}

/** Shared full-screen quad and the two programs used by the compositor. */
class GlKit {
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    val oes = GlProgram(VS, FS_OES)
    val layer = GlProgram(VS, FS_LAYER)
    private val mat = FloatArray(16)

    private fun drawQuad(p: GlProgram) {
        GLES30.glEnableVertexAttribArray(p.aPos)
        GLES30.glVertexAttribPointer(p.aPos, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(p.aPos)
    }

    /** Draws an external (camera) texture through [texMatrix] into the current viewport. */
    fun drawOes(tex: Int, texMatrix: Affine) {
        GLES30.glUseProgram(oes.id)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES30.glUniform1i(oes.u("uTex"), 0)
        GLES30.glUniformMatrix4fv(oes.u("uTexMatrix"), 1, false, texMatrix.toMat4(mat), 0)
        drawQuad(oes)
    }

    /** Draws a 2D texture into the window rectangle (x, y, w, h; GL bottom-left origin). */
    fun drawLayer(tex: Int, texMatrix: Affine, x: Int, y: Int, w: Int, h: Int, radiusPx: Float, borderPx: Float, borderRgba: FloatArray, alpha: Float = 1f) {
        if (w <= 0 || h <= 0) return
        GLES30.glViewport(x, y, w, h)
        GLES30.glUseProgram(layer.id)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glUniform1i(layer.u("uTex"), 0)
        GLES30.glUniformMatrix4fv(layer.u("uTexMatrix"), 1, false, texMatrix.toMat4(mat), 0)
        GLES30.glUniform4f(layer.u("uRect"), x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat())
        GLES30.glUniform1f(layer.u("uRadius"), radiusPx)
        GLES30.glUniform1f(layer.u("uBorder"), borderPx)
        GLES30.glUniform4f(layer.u("uBorderColor"), borderRgba[0], borderRgba[1], borderRgba[2], borderRgba[3])
        GLES30.glUniform1f(layer.u("uAlpha"), alpha)
        drawQuad(layer)
    }

    companion object {
        fun createTexture2D(w: Int, h: Int, linear: Boolean = true): Int {
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
            val f = if (linear) GLES30.GL_LINEAR else GLES30.GL_NEAREST
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, f)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, f)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, w, h)
            return t[0]
        }

        fun createOesTexture(): Int {
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            return t[0]
        }

        fun createFramebuffer(tex: Int): Int {
            val f = IntArray(1)
            GLES30.glGenFramebuffers(1, f, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
            val st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            check(st == GLES30.GL_FRAMEBUFFER_COMPLETE) { "FBO incomplete 0x${Integer.toHexString(st)}" }
            return f[0]
        }

        fun deleteTexture(t: Int) { if (t != 0) GLES30.glDeleteTextures(1, intArrayOf(t), 0) }
        fun deleteFramebuffer(f: Int) { if (f != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(f), 0) }
    }
}
