package studio.mpcperformance.collab

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import studio.mpcperformance.core.collab.PcmAssembler
import java.nio.ByteOrder

/** The collaboration video to play along with: decoded audio in memory, video read on demand. */
class BaseTrack(
    val uri: Uri,
    val name: String,
    val sampleRate: Int,
    val channels: Int,
    val pcm: ShortArray,
    val frames: Long,
    val hasVideo: Boolean,
    val videoWidth: Int,
    val videoHeight: Int,
    val rotation: Int,
    val notes: List<String>,
) {
    val durationMs: Long get() = frames * 1000 / sampleRate
    /** Displayed aspect (w/h) after rotation. */
    val displayAspect: Float get() = if (videoWidth <= 0 || videoHeight <= 0) 9f / 16f
        else if (rotation % 180 == 0) videoWidth.toFloat() / videoHeight else videoHeight.toFloat() / videoWidth
}

object BaseTrackLoader {
    private const val MAX_SECONDS = 300L

    /**
     * Decodes the whole audio track (stories are short) so playback can be scheduled to the sample.
     * Samples are placed by presentation time: index 0 = media time 0 of the file.
     */
    fun load(ctx: Context, uri: Uri, onProgress: (Float) -> Unit): BaseTrack {
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: "video della collab"
        val ex = MediaExtractor()
        ex.setDataSource(ctx, uri, null)
        var audioIdx = -1; var videoIdx = -1
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (audioIdx < 0 && mime.startsWith("audio/")) audioIdx = i
            if (videoIdx < 0 && mime.startsWith("video/")) videoIdx = i
        }
        if (audioIdx < 0) { ex.release(); throw IllegalArgumentException("Il video non contiene una traccia audio") }
        val vf = if (videoIdx >= 0) ex.getTrackFormat(videoIdx) else null
        val af = ex.getTrackFormat(audioIdx)
        val durUs = if (af.containsKey(MediaFormat.KEY_DURATION)) af.getLong(MediaFormat.KEY_DURATION) else 0L
        ex.selectTrack(audioIdx)
        val dec = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME)!!)
        dec.configure(af, null, null, 0)
        dec.start()
        val info = MediaCodec.BufferInfo()
        var rate = af.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var inCh = af.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var asm: PcmAssembler? = null
        var tmp = ShortArray(0)
        var inEos = false; var outEos = false
        val notes = ArrayList<String>()
        try {
            while (!outEos) {
                if (!inEos) {
                    val i = dec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val b = dec.getInputBuffer(i)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                        else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    rate = dec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    inCh = dec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    asm = null
                } else if (o >= 0) {
                    val outCh = inCh.coerceAtMost(2)
                    val a = asm ?: PcmAssembler(rate, outCh, rate * MAX_SECONDS).also { asm = it }
                    val b = dec.getOutputBuffer(o)!!
                    b.position(info.offset); b.limit(info.offset + info.size)
                    val sb = b.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val n = sb.remaining() / inCh
                    if (n > 0) {
                        if (tmp.size < n * outCh) tmp = ShortArray(n * outCh)
                        if (inCh == outCh) sb.get(tmp, 0, n * outCh)
                        else for (f in 0 until n) for (c in 0 until inCh) { val v = sb.get(); if (c < outCh) tmp[f * outCh + c] = v }
                        a.add(info.presentationTimeUs, tmp, n)
                        if (durUs > 0) onProgress((info.presentationTimeUs.toFloat() / durUs).coerceIn(0f, 1f))
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                }
            }
        } finally {
            runCatching { dec.stop() }; dec.release(); ex.release()
        }
        val a = asm ?: throw IllegalStateException("Nessun audio decodificato")
        if (a.truncated) notes += "Video più lungo di ${MAX_SECONDS / 60} minuti: usati solo i primi ${MAX_SECONDS / 60}"
        if (a.gapsFilled > 0) notes += "Audio che parte dopo l'inizio del video: inseriti ${a.gapsFilled * 1000 / rate} ms di silenzio iniziale"
        val rot = vf?.let { if (it.containsKey(MediaFormat.KEY_ROTATION)) it.getInteger(MediaFormat.KEY_ROTATION) else 0 } ?: 0
        return BaseTrack(
            uri, name, rate, a.channels, a.toArray(), a.frames,
            vf != null, vf?.getInteger(MediaFormat.KEY_WIDTH) ?: 0, vf?.getInteger(MediaFormat.KEY_HEIGHT) ?: 0, rot, notes,
        )
    }
}
