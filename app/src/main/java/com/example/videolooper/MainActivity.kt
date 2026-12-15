package com.example.videolooper

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.min

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private var videoUri: Uri? = null
    private var audioUri: Uri? = null
    private var transformer: Transformer? = null
    private var tempFile: File? = null
    private var running = false
    private var phase = "Merender"
    @Volatile private var runId = 0
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tvVideo: TextView
    private lateinit var tvAudio: TextView
    private lateinit var tvStatus: TextView
    private lateinit var cbAuto: CheckBox
    private lateinit var cbFast: CheckBox
    private lateinit var etMinutes: EditText
    private lateinit var bar: ProgressBar
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var btnVideo: Button
    private lateinit var btnAudio: Button

    private val pickVideo = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            videoUri = uri
            tvVideo.text = displayName(uri)
        }
    }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            audioUri = uri
            tvAudio.text = displayName(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvVideo = findViewById(R.id.tvVideo)
        tvAudio = findViewById(R.id.tvAudio)
        tvStatus = findViewById(R.id.tvStatus)
        cbAuto = findViewById(R.id.cbAuto)
        cbFast = findViewById(R.id.cbFast)
        etMinutes = findViewById(R.id.etMinutes)
        bar = findViewById(R.id.bar)
        btnStart = findViewById(R.id.btnStart)
        btnCancel = findViewById(R.id.btnCancel)
        btnVideo = findViewById(R.id.btnVideo)
        btnAudio = findViewById(R.id.btnAudio)

        btnVideo.setOnClickListener { pickVideo.launch("video/*") }
        btnAudio.setOnClickListener { pickAudio.launch("audio/*") }
        cbAuto.setOnCheckedChangeListener { _, checked -> etMinutes.isEnabled = !checked }
        btnStart.setOnClickListener { startRender() }
        btnCancel.setOnClickListener { cancelRender() }
    }

    override fun onDestroy() {
        runId++
        handler.removeCallbacksAndMessages(null)
        if (running) transformer?.cancel()
        super.onDestroy()
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return uri.lastPathSegment ?: "file"
    }

    private fun durationMs(uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            r.release()
        }
    }

    private fun rotation(uri: Uri): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            r.release()
        }
    }

    private fun isAac(uri: Uri): Boolean {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(this, uri, null)
            var result = false
            for (i in 0 until ex.trackCount) {
                val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    result = mime == "audio/mp4a-latm"
                    break
                }
            }
            result
        } catch (e: Exception) {
            false
        } finally {
            ex.release()
        }
    }

    private fun setBusy(busy: Boolean) {
        running = busy
        btnStart.isEnabled = !busy
        btnCancel.isEnabled = busy
        btnVideo.isEnabled = !busy
        btnAudio.isEnabled = !busy
        cbFast.isEnabled = !busy
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun startRender() {
        val v = videoUri
        val a = audioUri
        if (v == null || a == null) {
            Toast.makeText(this, "Pilih video dan musik dulu.", Toast.LENGTH_SHORT).show()
            return
        }
        val audioMs = durationMs(a)
        if (audioMs <= 0) {
            Toast.makeText(this, "Durasi musik tidak terbaca.", Toast.LENGTH_LONG).show()
            return
        }
        val totalMs: Long = if (cbAuto.isChecked) {
            audioMs
        } else {
            val minutes = etMinutes.text.toString().replace(',', '.').toDoubleOrNull()
            if (minutes == null || minutes <= 0) {
                Toast.makeText(this, "Durasi manual tidak valid.", Toast.LENGTH_SHORT).show()
                return
            }
            (minutes * 60_000).toLong()
        }
        if (cbFast.isChecked) startFast(v, a, totalMs) else startReencode(v, a, audioMs, totalMs)
    }

    // ---------------------------------------------------------------------
    // MODE CEPAT: salin sampel video berulang-ulang tanpa render ulang
    // ---------------------------------------------------------------------

    private fun startFast(v: Uri, a: Uri, totalMs: Long) {
        val id = ++runId
        bar.progress = 0
        setBusy(true)
        if (isAac(a)) {
            tvStatus.text = "Menyusun video (mode cepat)..."
            runMux(v, a, totalMs * 1000, null, id)
        } else {
            // Musik bukan AAC (mis. MP3): konversi dulu ke AAC (audio saja, cepat).
            phase = "Mengonversi musik"
            tvStatus.text = "Mengonversi musik ke AAC..."
            val tmpAudio = File(cacheDir, "audio_${System.currentTimeMillis()}.m4a")
            val item = EditedMediaItem.Builder(MediaItem.fromUri(a)).setRemoveVideo(true).build()
            val t = Transformer.Builder(this)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (runId != id) {
                            tmpAudio.delete()
                            return
                        }
                        handler.removeCallbacksAndMessages(null)
                        runMux(v, Uri.fromFile(tmpAudio), totalMs * 1000, tmpAudio, id)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        tmpAudio.delete()
                        if (runId != id) return
                        handler.removeCallbacksAndMessages(null)
                        setBusy(false)
                        tvStatus.text = "Gagal mengonversi musik: ${exportException.message}"
                    }
                })
                .build()
            transformer = t
            t.start(item, tmpAudio.absolutePath)
            pollProgress()
        }
    }

    private fun runMux(v: Uri, a: Uri, totalUs: Long, tmpAudio: File?, id: Int) {
        tvStatus.text = "Menyusun video (mode cepat)..."
        bar.progress = 0
        val out = File(cacheDir, "loop_${System.currentTimeMillis()}.mp4")
        tempFile = out
        Thread {
            var err: String? = null
            try {
                muxLoop(v, a, totalUs, out, id)
                if (runId == id) saveToMovies(out)
            } catch (e: CancellationException) {
                // dibatalkan pengguna
            } catch (e: Exception) {
                err = e.message ?: e.javaClass.simpleName
            } finally {
                out.delete()
                tmpAudio?.delete()
            }
            runOnUiThread {
                if (runId == id) {
                    setBusy(false)
                    if (err == null) {
                        bar.progress = 100
                        tvStatus.text = "Selesai! Tersimpan di Movies/VideoLooper."
                    } else {
                        tvStatus.text = "Gagal: $err\nCoba matikan \"Mode cepat\" lalu ulangi."
                    }
                }
            }
        }.start()
    }

    private fun muxLoop(v: Uri, a: Uri, totalUs: Long, out: File, id: Int) {
        val video = LoopReader(this, v, true, totalUs)
        val audio = try {
            LoopReader(this, a, false, totalUs)
        } catch (e: Exception) {
            video.release()
            throw e
        }
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        try {
            val rot = rotation(v)
            if (rot != 0) muxer.setOrientationHint(rot)
            val vTrack = muxer.addTrack(video.format)
            val aTrack = muxer.addTrack(audio.format)
            muxer.start()
            started = true

            val info = MediaCodec.BufferInfo()
            var lastUi = 0L
            while (true) {
                if (runId != id) throw CancellationException()
                val vt = video.timeUs
                val at = audio.timeUs
                if (vt < 0 && at < 0) break
                val useVideo = at < 0 || (vt >= 0 && vt <= at)
                val r = if (useVideo) video else audio
                info.set(0, r.size, r.timeUs, r.muxFlags())
                muxer.writeSampleData(if (useVideo) vTrack else aTrack, r.buffer, info)
                val t = r.timeUs
                r.consume()

                val now = SystemClock.uptimeMillis()
                if (now - lastUi > 300) {
                    lastUi = now
                    val p = (t * 100 / totalUs).toInt().coerceIn(0, 100)
                    runOnUiThread {
                        if (runId == id) {
                            bar.progress = p
                            tvStatus.text = "Menyusun video... $p%"
                        }
                    }
                }
            }
        } finally {
            try {
                if (started) muxer.stop()
            } catch (_: Exception) {
            }
            muxer.release()
            video.release()
            audio.release()
        }
    }

    /** Membaca satu track dari file dan mengulangnya terus sampai totalUs. */
    private class LoopReader(ctx: Context, uri: Uri, video: Boolean, private val totalUs: Long) {
        private val extractor = MediaExtractor()
        val format: MediaFormat
        val buffer: ByteBuffer
        var size = 0
        var timeUs = -1L
        private var flags = 0
        private var minPts = 0L
        private var loopUs = 0L
        private var offsetUs = 0L

        init {
            extractor.setDataSource(ctx, uri, null)
            val prefix = if (video) "video/" else "audio/"
            var idx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) {
                    idx = i
                    fmt = f
                    break
                }
            }
            if (idx < 0 || fmt == null) {
                extractor.release()
                throw IllegalStateException(
                    if (video) "File video tidak punya track gambar" else "File musik tidak punya track audio"
                )
            }
            format = fmt
            extractor.selectTrack(idx)

            val maxIn = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            buffer = ByteBuffer.allocate(maxOf(maxIn, if (video) 4 shl 20 else 256 shl 10))

            // Pass pertama: cari rentang waktu satu putaran.
            var mn = Long.MAX_VALUE
            var mx = Long.MIN_VALUE
            var n = 0
            while (true) {
                val t = extractor.sampleTime
                if (t < 0) break
                if (t < mn) mn = t
                if (t > mx) mx = t
                n++
                if (!extractor.advance()) break
            }
            if (n == 0) {
                extractor.release()
                throw IllegalStateException("Track kosong")
            }
            val frameDur = if (n > 1) (mx - mn) / (n - 1) else 40_000L
            minPts = mn
            loopUs = (mx - mn) + frameDur
            if (loopUs <= 0) loopUs = 40_000L
            extractor.seekTo(minPts, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            load()
        }

        private fun load() {
            while (true) {
                val n = extractor.readSampleData(buffer, 0)
                if (n < 0) {
                    offsetUs += loopUs
                    if (offsetUs >= totalUs) {
                        timeUs = -1
                        return
                    }
                    extractor.seekTo(minPts, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    continue
                }
                val t = extractor.sampleTime - minPts + offsetUs
                if (t >= totalUs) {
                    timeUs = -1
                    return
                }
                size = n
                flags = extractor.sampleFlags
                timeUs = t
                return
            }
        }

        fun consume() {
            extractor.advance()
            load()
        }

        fun muxFlags(): Int =
            if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0

        fun release() {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------------
    // MODE RENDER ULANG (cadangan, lebih lambat tapi lebih kompatibel)
    // ---------------------------------------------------------------------

    private fun startReencode(v: Uri, a: Uri, audioMs: Long, totalMs: Long) {
        if (totalMs / audioMs > 500) {
            Toast.makeText(this, "Durasi terlalu panjang dibanding musik.", Toast.LENGTH_LONG).show()
            return
        }

        val videoItem = EditedMediaItem.Builder(MediaItem.fromUri(v))
            .setRemoveAudio(true)
            .build()
        val videoSeq = EditedMediaItemSequence.Builder(videoItem)
            .setIsLooping(true)
            .build()

        val audioItems = mutableListOf<EditedMediaItem>()
        var remaining = totalMs
        while (remaining > 0) {
            val len = min(remaining, audioMs)
            val mi = MediaItem.Builder().setUri(a).apply {
                if (len < audioMs) {
                    setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(0)
                            .setEndPositionMs(len)
                            .build()
                    )
                }
            }.build()
            audioItems += EditedMediaItem.Builder(mi).setRemoveVideo(true).build()
            remaining -= len
        }
        val audioSeq = EditedMediaItemSequence.Builder(*audioItems.toTypedArray()).build()

        val composition = Composition.Builder(videoSeq, audioSeq).build()

        val out = File(cacheDir, "loop_${System.currentTimeMillis()}.mp4")
        tempFile = out

        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    onRenderDone(out)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    handler.removeCallbacksAndMessages(null)
                    out.delete()
                    setBusy(false)
                    tvStatus.text = "Gagal: ${exportException.message}"
                }
            })
            .build()
        transformer = t

        runId++
        phase = "Merender"
        bar.progress = 0
        tvStatus.text = "Merender..."
        setBusy(true)
        t.start(composition, out.absolutePath)
        pollProgress()
    }

    private fun pollProgress() {
        val t = transformer ?: return
        if (!running) return
        val holder = ProgressHolder()
        val state = t.getProgress(holder)
        if (state != Transformer.PROGRESS_STATE_NOT_STARTED &&
            state != Transformer.PROGRESS_STATE_UNAVAILABLE
        ) {
            bar.progress = holder.progress
            tvStatus.text = "$phase... ${holder.progress}%"
        }
        handler.postDelayed({ pollProgress() }, 500)
    }

    private fun cancelRender() {
        if (!running) return
        runId++
        transformer?.cancel()
        handler.removeCallbacksAndMessages(null)
        tempFile?.delete()
        setBusy(false)
        bar.progress = 0
        tvStatus.text = "Dibatalkan."
    }

    private fun onRenderDone(file: File) {
        handler.removeCallbacksAndMessages(null)
        bar.progress = 100
        tvStatus.text = "Menyimpan ke galeri..."
        Thread {
            val result = try {
                saveToMovies(file)
                null
            } catch (e: Exception) {
                e.message ?: "error"
            } finally {
                file.delete()
            }
            runOnUiThread {
                setBusy(false)
                tvStatus.text =
                    if (result == null) "Selesai! Tersimpan di Movies/VideoLooper." else "Gagal menyimpan: $result"
            }
        }.start()
    }

    private fun saveToMovies(file: File) {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "loop_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoLooper")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Tidak bisa membuat file tujuan")
        contentResolver.openOutputStream(uri)!!.use { os ->
            file.inputStream().use { it.copyTo(os) }
        }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
    }
}
