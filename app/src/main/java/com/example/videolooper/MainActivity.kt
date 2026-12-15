package com.example.videolooper

import android.content.ContentValues
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private var videoUri: Uri? = null
    private var audioUri: Uri? = null
    private var transformer: Transformer? = null
    private var tempFile: File? = null
    private var running = false
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tvVideo: TextView
    private lateinit var tvAudio: TextView
    private lateinit var tvStatus: TextView
    private lateinit var cbAuto: CheckBox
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

    private fun setBusy(busy: Boolean) {
        running = busy
        btnStart.isEnabled = !busy
        btnCancel.isEnabled = busy
        btnVideo.isEnabled = !busy
        btnAudio.isEnabled = !busy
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
            val min = etMinutes.text.toString().replace(',', '.').toDoubleOrNull()
            if (min == null || min <= 0) {
                Toast.makeText(this, "Durasi manual tidak valid.", Toast.LENGTH_SHORT).show()
                return
            }
            (min * 60_000).toLong()
        }
        if (totalMs / audioMs > 500) {
            Toast.makeText(this, "Durasi terlalu panjang dibanding musik.", Toast.LENGTH_LONG).show()
            return
        }

        // Video: diulang terus (loop). Audio: urutan non-loop yang panjangnya = durasi total,
        // jadi komposisi berhenti tepat saat audio selesai.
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
            tvStatus.text = "Merender... ${holder.progress}%"
        }
        handler.postDelayed({ pollProgress() }, 500)
    }

    private fun cancelRender() {
        if (!running) return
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
                tvStatus.text = if (result == null) "Selesai! Tersimpan di Movies/VideoLooper." else "Gagal menyimpan: $result"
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
