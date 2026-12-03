package studio.mpcperformance.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import studio.mpcperformance.core.layout.Composition
import studio.mpcperformance.core.layout.LayoutPreset
import studio.mpcperformance.core.layout.NRect
import studio.mpcperformance.core.layout.OutputAspect
import studio.mpcperformance.core.layout.PipState
import studio.mpcperformance.record.MicMode
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class Resolution(val shortSide: Int, val label: String) { FHD(1080, "Full HD"), UHD(2160, "4K") }

data class StudioSettings(
    val host: String = "",
    val port: Int = 7447,
    val rememberPassword: Boolean = true,
    val autoReconnect: Boolean = true,
    val shareAudio: Boolean = true,
    /** false: request PCM16 only (exact samples). true: allow compressed codecs (ADPCM is lossy). */
    val allowCompressedAudio: Boolean = false,
    /** true: request only exact-pixel screen codecs (no JPEG). */
    val losslessScreen: Boolean = false,
    val lowPower: Boolean = false,
    val allowRemoteControl: Boolean = false,
    val aspect: OutputAspect = OutputAspect.PORTRAIT_9_16,
    val resolution: Resolution = Resolution.FHD,
    val fps: Int = 60,
    val separateCamera: Boolean = false,
    val separateScreen: Boolean = false,
    val saveWav: Boolean = true,
    val micMode: MicMode = MicMode.OFF,
    val micGain: Float = 1f,
    val monitor: Boolean = false,
    val monitorVolume: Float = 0.8f,
    val frontCamera: Boolean = false,
    val mirrorCamera: Boolean = false,
    val rotationFix: Int = 0,
    val stabilization: Boolean = false,
    val lockExposure: Boolean = false,
    val zoom: Float = 1f,
    val composition: Composition = Composition(),
    /** Calibrated latencies (ms) or null = estimated automatically. */
    val audioLatencyMs: Float? = null,
    val screenLatencyMs: Float? = null,
    val audioTrimMs: Float = 0f,
    val screenTrimMs: Float = 0f,
    // Collab mode (playing along with someone else's video)
    val collabShowVideo: Boolean = true,
    val collabVolume: Float = 0.8f,
    val collabCountdownS: Int = 3,
    val collabAutoStop: Boolean = true,
    /** Positive = your part is placed later relative to the collaboration. */
    val collabTrimMs: Float = 0f,
    /** While the collaboration plays, also hear the MPC (Remote Screen audio) in the phone headphones. */
    val collabMonitorMpc: Boolean = false,
    val collabMpcVolume: Float = 0.9f,
)

class SettingsStore(ctx: Context) {
    private val p = ctx.getSharedPreferences("studio", Context.MODE_PRIVATE)

    fun load(): StudioSettings {
        val d = StudioSettings()
        fun rect(prefix: String) = NRect(p.getFloat("${prefix}l", 0f), p.getFloat("${prefix}t", 0f), p.getFloat("${prefix}r", 1f), p.getFloat("${prefix}b", 1f))
        val comp = Composition(
            preset = enumOr(p.getString("preset", null), d.composition.preset),
            aspect = enumOr(p.getString("aspect", null), d.aspect),
            mpcPip = PipState(p.getFloat("mpcPipX", d.composition.mpcPip.cx), p.getFloat("mpcPipY", d.composition.mpcPip.cy), p.getFloat("mpcPipW", d.composition.mpcPip.width)),
            cameraPip = PipState(p.getFloat("camPipX", d.composition.cameraPip.cx), p.getFloat("camPipY", d.composition.cameraPip.cy), p.getFloat("camPipW", d.composition.cameraPip.width)),
            mpcCrop = rect("mpcCrop"), cameraCrop = rect("camCrop"),
            splitRatio = p.getFloat("split", 0.5f), splitSwap = p.getBoolean("splitSwap", false),
        )
        return StudioSettings(
            host = p.getString("host", "") ?: "",
            port = p.getInt("port", 7447),
            rememberPassword = p.getBoolean("rememberPw", true),
            autoReconnect = p.getBoolean("autoReconnect", true),
            shareAudio = p.getBoolean("shareAudio", true),
            allowCompressedAudio = p.getBoolean("compressedAudio", false),
            losslessScreen = p.getBoolean("losslessScreen", false),
            lowPower = p.getBoolean("lowPower", false),
            allowRemoteControl = false, // never restored: remote control must be enabled explicitly each session
            aspect = comp.aspect,
            resolution = enumOr(p.getString("resolution", null), d.resolution),
            fps = p.getInt("fps", 60),
            separateCamera = p.getBoolean("sepCam", false),
            separateScreen = p.getBoolean("sepScreen", false),
            saveWav = p.getBoolean("saveWav", true),
            micMode = enumOr(p.getString("micMode", null), MicMode.OFF),
            micGain = p.getFloat("micGain", 1f),
            monitor = p.getBoolean("monitor", false),
            monitorVolume = p.getFloat("monitorVol", 0.8f),
            frontCamera = p.getBoolean("front", false),
            mirrorCamera = p.getBoolean("mirror", false),
            rotationFix = p.getInt("rotFix", 0),
            stabilization = p.getBoolean("stab", false),
            lockExposure = p.getBoolean("aeLock", false),
            zoom = p.getFloat("zoom", 1f),
            composition = comp,
            audioLatencyMs = if (p.contains("audioLat")) p.getFloat("audioLat", 0f) else null,
            screenLatencyMs = if (p.contains("screenLat")) p.getFloat("screenLat", 0f) else null,
            audioTrimMs = p.getFloat("audioTrim", 0f),
            screenTrimMs = p.getFloat("screenTrim", 0f),
            collabShowVideo = p.getBoolean("collabVideo", true),
            collabVolume = p.getFloat("collabVol", 0.8f),
            collabCountdownS = p.getInt("collabCountdown", 3),
            collabAutoStop = p.getBoolean("collabAutoStop", true),
            collabTrimMs = p.getFloat("collabTrim", 0f),
            collabMonitorMpc = p.getBoolean("collabMonitorMpc2", false),
            collabMpcVolume = p.getFloat("collabMpcVol", 0.9f),
        )
    }

    fun save(s: StudioSettings) {
        val c = s.composition
        p.edit().apply {
            putString("host", s.host); putInt("port", s.port); putBoolean("rememberPw", s.rememberPassword)
            putBoolean("autoReconnect", s.autoReconnect); putBoolean("shareAudio", s.shareAudio)
            putBoolean("compressedAudio", s.allowCompressedAudio); putBoolean("losslessScreen", s.losslessScreen)
            putBoolean("lowPower", s.lowPower)
            putString("preset", c.preset.name); putString("aspect", c.aspect.name); putString("resolution", s.resolution.name)
            putInt("fps", s.fps); putBoolean("sepCam", s.separateCamera); putBoolean("sepScreen", s.separateScreen)
            putBoolean("saveWav", s.saveWav); putString("micMode", s.micMode.name); putFloat("micGain", s.micGain)
            putBoolean("monitor", s.monitor); putFloat("monitorVol", s.monitorVolume)
            putBoolean("front", s.frontCamera); putBoolean("mirror", s.mirrorCamera); putInt("rotFix", s.rotationFix)
            putBoolean("stab", s.stabilization); putBoolean("aeLock", s.lockExposure); putFloat("zoom", s.zoom)
            putFloat("mpcPipX", c.mpcPip.cx); putFloat("mpcPipY", c.mpcPip.cy); putFloat("mpcPipW", c.mpcPip.width)
            putFloat("camPipX", c.cameraPip.cx); putFloat("camPipY", c.cameraPip.cy); putFloat("camPipW", c.cameraPip.width)
            for ((pre, r) in listOf("mpcCrop" to c.mpcCrop, "camCrop" to c.cameraCrop)) {
                putFloat("${pre}l", r.l); putFloat("${pre}t", r.t); putFloat("${pre}r", r.r); putFloat("${pre}b", r.b)
            }
            putFloat("split", c.splitRatio); putBoolean("splitSwap", c.splitSwap)
            if (s.audioLatencyMs != null) putFloat("audioLat", s.audioLatencyMs) else remove("audioLat")
            if (s.screenLatencyMs != null) putFloat("screenLat", s.screenLatencyMs) else remove("screenLat")
            putFloat("audioTrim", s.audioTrimMs); putFloat("screenTrim", s.screenTrimMs)
            putBoolean("collabVideo", s.collabShowVideo); putFloat("collabVol", s.collabVolume); putInt("collabCountdown", s.collabCountdownS)
            putBoolean("collabAutoStop", s.collabAutoStop); putFloat("collabTrim", s.collabTrimMs)
            putBoolean("collabMonitorMpc2", s.collabMonitorMpc); putFloat("collabMpcVol", s.collabMpcVolume)
        }.apply()
    }

    fun savePassword(pw: String?) {
        if (pw.isNullOrEmpty()) { p.edit().remove("pw").apply(); return }
        runCatching { p.edit().putString("pw", SecretBox.encrypt(pw)).apply() }
    }

    fun loadPassword(): String = p.getString("pw", null)?.let { runCatching { SecretBox.decrypt(it) }.getOrNull() } ?: ""

    fun getInt(key: String, def: Int) = p.getInt(key, def)
    fun putInt(key: String, v: Int) = p.edit().putInt(key, v).apply()

    private inline fun <reified E : Enum<E>> enumOr(name: String?, def: E): E = runCatching { enumValueOf<E>(name!!) }.getOrDefault(def)
}

/** AES-GCM with a non-exportable key in the Android Keystore; used only for the Remote Screen password. */
object SecretBox {
    private const val ALIAS = "mpc_remote_screen_pw"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return g.generateKey()
    }

    fun encrypt(s: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(s.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    fun decrypt(s: String): String {
        val (iv, ct) = s.split(":").let { Base64.decode(it[0], Base64.NO_WRAP) to Base64.decode(it[1], Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return String(c.doFinal(ct), Charsets.UTF_8)
    }
}
