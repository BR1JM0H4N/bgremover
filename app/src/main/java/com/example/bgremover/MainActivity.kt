package com.example.bgremover

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.File

@Suppress("DEPRECATION")
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var pick: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        pick = Button(this).apply {
            text = "Pick video"
            setOnClickListener { onPick() }
        }
        status = TextView(this).apply {
            text = "Ready"
            textSize = 16f
            setPadding(0, 32, 0, 0)
        }
        root.addView(pick)
        root.addView(status)
        setContentView(root)
    }

    private fun onPick() {
        if (!Environment.isExternalStorageManager()) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            status.text = "Allow 'All files access', come back, tap Pick video."
            return
        }
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "video/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }, 1
        )
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        pick.isEnabled = false
        Thread {
            try {
                process(uri)
            } catch (e: Throwable) {
                ui("Error: $e")
            } finally {
                runOnUiThread { pick.isEnabled = true }
            }
        }.start()
    }

    private fun ui(s: String) = runOnUiThread { status.text = s }

    private fun process(uri: Uri) {
        val mmr = MediaMetadataRetriever()
        mmr.setDataSource(this, uri)

        fun meta(k: Int) = mmr.extractMetadata(k)
        val durMs = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        val frameCount = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
        val fps = if (frameCount != null && durMs > 0) frameCount * 1000.0 / durMs else 30.0
        val total = (durMs / 1000.0 * fps).toInt()

        val vw = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
        val vh = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
        val rot = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val (rw, rh) = if (rot == 90 || rot == 270) vh to vw else vw to vh
        val sc = minOf(1f, 720f / maxOf(rw, rh))      // output long side; raise for more detail
        val tw = (rw * sc).toInt() and -2             // H.264 needs even sizes
        val th = (rh * sc).toInt() and -2

        val outFile = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "BGRemover/matte_${System.currentTimeMillis()}.mp4"
        )
        outFile.parentFile!!.mkdirs()

        // --- encoder + muxer ---
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, tw, th).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, Math.round(fps).toInt())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val info = MediaCodec.BufferInfo()
        var track = -1
        var muxing = false

        fun drain(end: Boolean) {
            while (true) {
                val idx = enc.dequeueOutputBuffer(info, if (end) 10_000 else 0)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end) return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(enc.outputFormat); muxer.start(); muxing = true
                    }
                    idx >= 0 -> {
                        val buf = enc.getOutputBuffer(idx)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxing) muxer.writeSampleData(track, buf, info)
                        enc.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        fun nextInput(): Int {
            while (true) {
                val i = enc.dequeueInputBuffer(10_000)
                if (i >= 0) return i
                drain(false)
            }
        }

        val seg = Segmentation.getClient(
            SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build()
        )
        val ya = ByteArray(tw * th)
        var lastPts = 0L

        for (i in 0 until total) {
            val t = (i * 1_000_000.0 / fps).toLong()
            var src = mmr.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, tw, th) ?: continue
            if (src.width != tw || src.height != th) src = Bitmap.createScaledBitmap(src, tw, th, true)

            val mask = Tasks.await(seg.process(InputImage.fromBitmap(src, 0)))
            val fb = mask.buffer.asFloatBuffer()
            for (k in ya.indices) {
                val x = ((fb.get(k) - 0.35f) / 0.4f).coerceIn(0f, 1f)
                val a = x * x * (3f - 2f * x)
                ya[k] = (16f + a * 219f).toInt().toByte()   // limited range: black=16, white=235
            }
            src.recycle()

            val idx = nextInput()
            val img = enc.getInputImage(idx)!!
            val yp = img.planes[0]
            for (r in 0 until th) { yp.buffer.position(r * yp.rowStride); yp.buffer.put(ya, r * tw, tw) }
            for (p in 1..2) {
                val pl = img.planes[p]
                for (r in 0 until th / 2) for (c in 0 until tw / 2)
                    pl.buffer.put(r * pl.rowStride + c * pl.pixelStride, 128.toByte())
            }
            enc.queueInputBuffer(idx, 0, tw * th * 3 / 2, t, 0)
            lastPts = t
            drain(false)
            ui("Frame ${i + 1} / $total")
        }

        val eos = nextInput()
        enc.queueInputBuffer(eos, 0, 0, lastPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(true)
        enc.stop(); enc.release()
        if (muxing) muxer.stop()
        muxer.release()
        seg.close(); mmr.release()
        ui("Done:\n${outFile.path}\n${tw}x$th @ %.3f fps".format(fps))
    }
}
