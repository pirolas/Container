package studio.mpcperformance.record

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import studio.mpcperformance.core.media.Mp4Recovery
import studio.mpcperformance.core.media.WavWriter
import java.io.File
import java.io.FileOutputStream

/**
 * Finalizes recordings interrupted by a crash, a kill or a dead battery: rebuilds each MP4's moov from its
 * journal, fixes WAV headers, and publishes the files to the gallery. Runs at app start.
 */
object Recovery {
    data class Recovered(val name: String, val details: String)

    fun run(ctx: Context): List<Recovered> {
        val out = ArrayList<Recovered>()
        val root = SessionJournal.root(ctx)
        for (dir in root.listFiles().orEmpty()) {
            val f = File(dir, "session.json")
            if (!f.exists()) { dir.deleteRecursively(); continue }
            val j = runCatching { JSONObject(f.readText()) }.getOrNull() ?: continue
            val state = j.optString("state")
            if (state == "finalized") {
                if (dir.lastModified() < System.currentTimeMillis() - 7L * 24 * 3600 * 1000) dir.deleteRecursively()
                continue
            }
            val rate = j.optInt("rate", 48000)
            val channels = j.optInt("channels", 2)
            val notes = ArrayList<String>()
            val arr = j.optJSONArray("outputs") ?: continue
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val kind = runCatching { OutputKind.valueOf(o.getString("kind")) }.getOrNull() ?: continue
                val uri = Uri.parse(o.getString("uri"))
                try {
                    val pfd = ctx.contentResolver.openFileDescriptor(uri, "rw") ?: continue
                    pfd.use {
                        val ch = FileOutputStream(it.fileDescriptor).channel
                        when (kind) {
                            OutputKind.COMPOSITE, OutputKind.CAMERA, OutputKind.SCREEN -> {
                                val jf = File(dir, "${kind.name.lowercase()}.journal")
                                if (jf.exists()) {
                                    val r = Mp4Recovery.recover(ch, jf.readBytes())
                                    notes += "${kind.name}: ${r.durationUs / 1_000_000} s"
                                }
                            }
                            OutputKind.MPC_WAV -> { WavWriter.repair(ch, rate, channels); notes += "WAV MPC" }
                            OutputKind.MIC_WAV -> { WavWriter.repair(ch, rate, 1); notes += "WAV mic" }
                            OutputKind.SYNC_JSON -> Unit
                        }
                    }
                    Outputs.publish(ctx.contentResolver, uri)
                } catch (e: Exception) {
                    Log.w("Recovery", "recover $uri", e)
                    notes += "${kind.name}: non recuperabile (${e.message})"
                    // An empty or unreadable pending file is useless in the gallery.
                    runCatching { ctx.contentResolver.delete(uri, null, null) }
                }
            }
            j.put("state", "finalized")
            f.writeText(j.toString(2))
            dir.listFiles()?.filter { it.name.endsWith(".journal") }?.forEach { it.delete() }
            out += Recovered(j.optString("base", dir.name), notes.joinToString(", "))
        }
        return out
    }
}
