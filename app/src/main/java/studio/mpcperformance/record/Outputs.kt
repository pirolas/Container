package studio.mpcperformance.record

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel

enum class OutputKind(val suffix: String, val mime: String) {
    COMPOSITE("", "video/mp4"),
    CAMERA("_camera", "video/mp4"),
    SCREEN("_display", "video/mp4"),
    MPC_WAV("_mpc", "audio/x-wav"),
    MIC_WAV("_mic", "audio/x-wav"),
    SYNC_JSON("_sync", "application/json"),
}

/** A file being written directly into the shared gallery (MediaStore, IS_PENDING until finished). */
class MediaOutput(val kind: OutputKind, val uri: Uri, private val pfd: ParcelFileDescriptor) {
    val channel: FileChannel = FileOutputStream(pfd.fileDescriptor).channel
    fun close() { runCatching { channel.close() }; runCatching { pfd.close() } }
}

object Outputs {
    const val FOLDER = "MPC Performance Studio"

    private fun collection(kind: OutputKind): Uri = when (kind) {
        OutputKind.COMPOSITE, OutputKind.CAMERA, OutputKind.SCREEN -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        OutputKind.MPC_WAV, OutputKind.MIC_WAV -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        OutputKind.SYNC_JSON -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    }

    private fun relativePath(kind: OutputKind): String = when (kind) {
        OutputKind.COMPOSITE, OutputKind.CAMERA, OutputKind.SCREEN -> "${Environment.DIRECTORY_MOVIES}/$FOLDER"
        OutputKind.MPC_WAV, OutputKind.MIC_WAV -> "${Environment.DIRECTORY_MUSIC}/$FOLDER"
        OutputKind.SYNC_JSON -> "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER"
    }

    fun create(ctx: Context, baseName: String, kind: OutputKind): MediaOutput {
        val ext = when (kind) { OutputKind.MPC_WAV, OutputKind.MIC_WAV -> "wav"; OutputKind.SYNC_JSON -> "json"; else -> "mp4" }
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$baseName${kind.suffix}.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(kind))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(collection(kind), v) ?: throw IllegalStateException("MediaStore insert failed for $kind")
        val pfd = cr.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("cannot open $uri")
        return MediaOutput(kind, uri, pfd)
    }

    fun publish(cr: ContentResolver, uri: Uri, durationMs: Long? = null) {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (durationMs != null) put(MediaStore.MediaColumns.DURATION, durationMs)
        }
        runCatching { cr.update(uri, v, null, null) }
    }

    fun freeBytes(): Long = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE)
}

/** Small JSON state file in app storage that lets an interrupted recording be finalized at next launch. */
class SessionJournal(val dir: File) {
    val stateFile = File(dir, "session.json")

    fun write(state: String, outputs: List<Pair<OutputKind, Uri>>, extra: JSONObject = JSONObject()) {
        val o = JSONObject(extra.toString())
        o.put("state", state)
        o.put("outputs", JSONArray().apply { outputs.forEach { (k, u) -> put(JSONObject().put("kind", k.name).put("uri", u.toString())) } })
        val tmp = File(dir, "session.json.tmp")
        tmp.writeText(o.toString(2))
        tmp.renameTo(stateFile)
    }

    fun journalFile(kind: OutputKind) = File(dir, "${kind.name.lowercase()}.journal")

    companion object {
        fun root(ctx: Context) = File(ctx.filesDir, "sessions").apply { mkdirs() }
    }
}
