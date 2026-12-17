package com.example.bgremover

import android.app.Activity
import android.content.Intent
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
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
        val t0 = System.currentTimeMillis()

        // ---------- input: sequential hardware decode ----------
        val ex = MediaExtractor()
        ex.setDataSource(this, uri, null)
        var vt = -1
        for (i in 0 until ex.trackCount) {
            val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith("video/")) { vt = i; break }
        }
        if (vt < 0) throw IllegalStateException("No video track")
        ex.selectTrack(vt)
        val inFmt = ex.getTrackFormat(vt)
        val mime = inFmt.getString(MediaFormat.KEY_MIME)!!
        val dw = inFmt.getInteger(MediaFormat.KEY_WIDTH)
        val dh = inFmt.getInteger(MediaFormat.KEY_HEIGHT)
        val rot = if (inFmt.containsKey(MediaFormat.KEY_ROTATION)) inFmt.getInteger(MediaFormat.KEY_ROTATION) else 0
        val fps = runCatching { inFmt.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrElse { 30 }.coerceIn(1, 120)
        val durUs = if (inFmt.containsKey(MediaFormat.KEY_DURATION)) inFmt.getLong(MediaFormat.KEY_DURATION) else 0L
        val estTotal = (durUs / 1_000_000.0 * fps).toInt()

        // upright output size (long side capped at 720; raise for more detail)
        val (rw, rh) = if (rot == 90 || rot == 270) dh to dw else dw to dh
        val sc = minOf(1f, 720f / maxOf(rw, rh))
        val tw = (rw * sc).toInt() and -2
        val th = (rh * sc).toInt() and -2

        inFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val dec = MediaCodec.createDecoderByType(mime)
        dec.configure(inFmt, null, null, 0)
        dec.start()

        // ---------- output: hardware H.264 encoder + muxer ----------
        val outFile = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "BGRemover/matte_${System.currentTimeMillis()}.mp4"
        )
        outFile.parentFile!!.mkdirs()

        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, tw, th).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val einfo = MediaCodec.BufferInfo()
        var track = -1
        var muxing = false

        fun drain(end: Boolean) {
            while (true) {
                val idx = enc.dequeueOutputBuffer(einfo, if (end) 10_000 else 0)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end) return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(enc.outputFormat); muxer.start(); muxing = true
                    }
                    idx >= 0 -> {
                        val buf = enc.getOutputBuffer(idx)!!
                        if (einfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) einfo.size = 0
                        if (einfo.size > 0 && muxing) muxer.writeSampleData(track, buf, einfo)
                        enc.releaseOutputBuffer(idx, false)
                        if (einfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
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

        // ---------- segmentation ----------
        val seg = Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                .enableRawSizeMask() // keep the mask at model size (256x256); we upsample ourselves
                .build()
        )

        val ya = ByteArray(tw * th)
        val chroma = ByteArray(tw) { 128.toByte() }
        val xi0 = IntArray(tw); val xi1 = IntArray(tw); val xw = FloatArray(tw)
        val yi0 = IntArray(th); val yi1 = IntArray(th); val yw = FloatArray(th)
        var tmw = 0
        var tmh = 0
        var alpha = FloatArray(0)

        fun axis(n: Int, m: Int, i0: IntArray, i1: IntArray, w: FloatArray) {
            for (i in 0 until n) {
                val s = ((i + 0.5f) * m / n - 0.5f).coerceIn(0f, (m - 1).toFloat())
                val a = s.toInt()
                i0[i] = a
                i1[i] = minOf(a + 1, m - 1)
                w[i] = s - a
            }
        }

        fun frame(img: Image, pts: Long) {
            val mask = Tasks.await(seg.process(InputImage.fromMediaImage(img, rot)))
            val mw = mask.width
            val mh = mask.height
            if (mw != tmw || mh != tmh) {
                tmw = mw; tmh = mh
                alpha = FloatArray(mw * mh)
                axis(tw, mw, xi0, xi1, xw)
                axis(th, mh, yi0, yi1, yw)
            }
            val al = alpha
            val bb = mask.buffer
            bb.rewind()
            bb.asFloatBuffer().get(al)
            for (k in al.indices) {
                val x = ((al[k] - 0.35f) / 0.4f).coerceIn(0f, 1f)
                al[k] = x * x * (3f - 2f * x)
            }

            // bilinear upsample 256x256 -> tw x th, straight into the Y plane (limited range 16..235)
            var o = 0
            for (y in 0 until th) {
                val r0 = yi0[y] * mw
                val r1 = yi1[y] * mw
                val wy = yw[y]
                for (x in 0 until tw) {
                    val a0 = xi0[x]
                    val a1 = xi1[x]
                    val wx = xw[x]
                    val top = al[r0 + a0] * (1f - wx) + al[r0 + a1] * wx
                    val bot = al[r1 + a0] * (1f - wx) + al[r1 + a1] * wx
                    val v = top * (1f - wy) + bot * wy
                    ya[o++] = (16f + v * 219f).toInt().toByte()
                }
            }

            val idx = nextInput()
            val ei = enc.getInputImage(idx)!!
            val yp = ei.planes[0]
            val yb = yp.buffer
            if (yp.rowStride == tw) {
                yb.position(0)
                yb.put(ya)
            } else {
                for (r in 0 until th) {
                    yb.position(r * yp.rowStride)
                    yb.put(ya, r * tw, tw)
                }
            }
            for (p in 1..2) {
                val pl = ei.planes[p]
                val pb = pl.buffer
                val rowBytes = (tw / 2 - 1) * pl.pixelStride + 1
                for (r in 0 until th / 2) {
                    pb.position(r * pl.rowStride)
                    pb.put(chroma, 0, rowBytes)
                }
            }
            enc.queueInputBuffer(idx, 0, tw * th * 3 / 2, pts, 0)
            drain(false)
        }

        // ---------- main loop ----------
        val dinfo = MediaCodec.BufferInfo()
        var inDone = false
        var outDone = false
        var n = 0
        var lastPts = 0L
        while (!outDone) {
            if (!inDone) {
                val ii = dec.dequeueInputBuffer(2000)
                if (ii >= 0) {
                    val sz = ex.readSampleData(dec.getInputBuffer(ii)!!, 0)
                    if (sz < 0) {
                        dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inDone = true
                    } else {
                        dec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }
            val oi = dec.dequeueOutputBuffer(dinfo, 2000)
            if (oi >= 0) {
                if (dinfo.size > 0) {
                    val img = dec.getOutputImage(oi)
                    if (img != null) {
                        lastPts = dinfo.presentationTimeUs
                        frame(img, lastPts)
                        n++
                        if (n % 5 == 0) ui("Frame $n / ~$estTotal  (${(System.currentTimeMillis() - t0) / 1000}s)")
                    }
                }
                dec.releaseOutputBuffer(oi, false)
                if (dinfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
            }
        }

        val eos = nextInput()
        enc.queueInputBuffer(eos, 0, 0, lastPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(true)
        enc.stop(); enc.release()
        if (muxing) muxer.stop()
        muxer.release()
        dec.stop(); dec.release()
        ex.release()
        seg.close()
        val secs = (System.currentTimeMillis() - t0) / 1000.0
        ui("Done in %.1f s\n%d frames, %dx%d\n%s".format(secs, n, tw, th, outFile.path))
    }
}
