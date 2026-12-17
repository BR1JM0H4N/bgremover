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
import android.widget.CheckBox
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
    private lateinit var sizeBox: CheckBox
    private val buttons = ArrayList<Button>()
    private var mode = 0 // 0 = B/W matte, 1 = green screen, 2 = packed (original | matte)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        sizeBox = CheckBox(this).apply {
            text = "Original size (unchecked = 720 max, faster)"
            isChecked = true
        }
        root.addView(sizeBox)
        fun btn(label: String, m: Int) {
            val b = Button(this).apply {
                text = label
                setOnClickListener { mode = m; onPick() }
            }
            buttons.add(b)
            root.addView(b)
        }
        btn("Matte (black & white)", 0)
        btn("Green screen", 1)
        btn("Packed (original | matte)", 2)
        status = TextView(this).apply {
            text = "Ready"
            textSize = 16f
            setPadding(0, 32, 0, 0)
        }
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
            status.text = "Allow 'All files access', come back, tap a button again."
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
        val m = mode
        val full = sizeBox.isChecked
        buttons.forEach { it.isEnabled = false }
        Thread {
            try {
                process(uri, m, full)
            } catch (e: Throwable) {
                ui("Error: $e")
            } finally {
                runOnUiThread { buttons.forEach { it.isEnabled = true } }
            }
        }.start()
    }

    private fun ui(s: String) = runOnUiThread { status.text = s }

    private fun process(uri: Uri, mode: Int, full: Boolean) {
        val t0 = System.currentTimeMillis()
        val avc = MediaFormat.MIMETYPE_VIDEO_AVC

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

        val stdSrc = if (inFmt.containsKey(MediaFormat.KEY_COLOR_STANDARD)) inFmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)
        else if (maxOf(dw, dh) >= 1280) MediaFormat.COLOR_STANDARD_BT709 else MediaFormat.COLOR_STANDARD_BT601_NTSC
        val bt601 = stdSrc == MediaFormat.COLOR_STANDARD_BT601_NTSC || stdSrc == MediaFormat.COLOR_STANDARD_BT601_PAL
        val tagStd = if (bt601) MediaFormat.COLOR_STANDARD_BT601_NTSC else MediaFormat.COLOR_STANDARD_BT709
        // pure green (0,255,0) in limited-range YUV
        val gY = if (bt601) 145 else 173
        val gU = if (bt601) 54 else 42
        val gV = if (bt601) 34 else 26

        // upright size
        val (rw, rh) = if (rot == 90 || rot == 270) dh to dw else dw to dh

        // ---------- encoder: pick an output size it supports ----------
        val enc = MediaCodec.createEncoderByType(avc)
        val vc = enc.codecInfo.getCapabilitiesForType(avc).videoCapabilities
        val wa = maxOf(2, vc.widthAlignment)
        val ha = maxOf(2, vc.heightAlignment)
        var sc = if (full) 1f else minOf(1f, 720f / maxOf(rw, rh))
        var tw0 = 2
        var th0 = 2
        while (true) {
            tw0 = maxOf(wa, (rw * sc).toInt() / wa * wa)
            th0 = maxOf(ha, (rh * sc).toInt() / ha * ha)
            val ow0 = if (mode == 2) tw0 * 2 else tw0
            if (vc.isSizeSupported(ow0, th0) || sc < 0.05f) break
            sc *= 0.85f
        }
        val tw = tw0
        val th = th0
        val ow = if (mode == 2) tw * 2 else tw // encoded width
        val cw = ow / 2
        val ch = th / 2

        val bpp = if (mode == 0) 0.08 else 0.2
        val brRaw = (ow.toLong() * th * fps * bpp).toLong().coerceIn(2_000_000L, 200_000_000L).toInt()
        val br = vc.bitrateRange.clamp(brRaw)

        val prefix = arrayOf("matte", "green", "packed")[mode]
        val outFile = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "BGRemover/${prefix}_${System.currentTimeMillis()}.mp4"
        )
        outFile.parentFile!!.mkdirs()

        val fmt = MediaFormat.createVideoFormat(avc, ow, th).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, br)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, tagStd)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val einfo = MediaCodec.BufferInfo()
        var track = -1
        var muxing = false

        // ---------- decoder ----------
        inFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val dec = MediaCodec.createDecoderByType(mime)
        dec.configure(inFmt, null, null, 0)
        dec.start()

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
                .enableRawSizeMask()
                .build()
        )

        // upright output pixel -> upright source pixel (nearest)
        val xmap = IntArray(tw) { ((it.toLong() * rw) / tw).toInt() }
        val ymap = IntArray(th) { ((it.toLong() * rh) / th).toInt() }
        // upright (ux,uy) -> decoded-frame (sx,sy):  sx = sx0 + sxx*ux + sxy*uy ; sy = sy0 + syx*ux + syy*uy
        val rc = when (rot) {
            90 -> intArrayOf(0, 0, 1, dh - 1, -1, 0)
            180 -> intArrayOf(dw - 1, -1, 0, dh - 1, 0, -1)
            270 -> intArrayOf(dw - 1, 0, -1, 0, 1, 0)
            else -> intArrayOf(0, 1, 0, 0, 0, 1)
        }
        val sx0 = rc[0]; val sxx = rc[1]; val sxy = rc[2]
        val sy0 = rc[3]; val syx = rc[4]; val syy = rc[5]

        val am = ByteArray(tw * th)            // alpha 0..255 at output size
        val yo = ByteArray(ow * th)
        val uo = ByteArray(cw * ch)
        val vo = ByteArray(cw * ch)
        val chroma128 = ByteArray(ow) { 128.toByte() }
        val xoffY = IntArray(tw)
        val xi0 = IntArray(tw); val xi1 = IntArray(tw); val xw = FloatArray(tw)
        val yi0 = IntArray(th); val yi1 = IntArray(th); val yw = FloatArray(th)
        var tmw = 0
        var tmh = 0
        var alpha = FloatArray(0)
        var sY = ByteArray(0)
        var sU = ByteArray(0)
        var sV = ByteArray(0)

        fun axis(n: Int, m: Int, i0: IntArray, i1: IntArray, w: FloatArray) {
            for (i in 0 until n) {
                val s = ((i + 0.5f) * m / n - 0.5f).coerceIn(0f, (m - 1).toFloat())
                val a = s.toInt()
                i0[i] = a
                i1[i] = minOf(a + 1, m - 1)
                w[i] = s - a
            }
        }

        fun grab(p: Image.Plane, cur: ByteArray): ByteArray {
            val b = p.buffer
            b.rewind()
            val n = b.remaining()
            val a = if (cur.size >= n) cur else ByteArray(n)
            b.get(a, 0, n)
            return a
        }

        fun frame(img: Image, pts: Long) {
            // 1) mask -> alpha bytes at output size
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
                    am[o++] = ((top * (1f - wy) + bot * wy) * 255f + 0.5f).toInt().toByte()
                }
            }

            // 2) build Y (and chroma) for the chosen mode
            if (mode == 0) {
                for (i in 0 until tw * th) {
                    val a = am[i].toInt() and 0xFF
                    yo[i] = (16 + a * 219 / 255).toByte()
                }
            } else {
                val p0 = img.planes[0]
                val p1 = img.planes[1]
                val p2 = img.planes[2]
                sY = grab(p0, sY); sU = grab(p1, sU); sV = grab(p2, sV)
                val yrs = p0.rowStride; val yps = p0.pixelStride
                val urs = p1.rowStride; val ups = p1.pixelStride
                val vrs = p2.rowStride; val vps = p2.pixelStride
                val c0 = sy0 * yrs + sx0 * yps
                val cxc = syx * yrs + sxx * yps
                val cyc = syy * yrs + sxy * yps
                for (x in 0 until tw) xoffY[x] = cxc * xmap[x]
                val sy_ = sY
                for (y in 0 until th) {
                    val rb = c0 + cyc * ymap[y]
                    val ob = y * ow
                    val ab = y * tw
                    for (x in 0 until tw) {
                        val ys = sy_[rb + xoffY[x]].toInt() and 0xFF
                        if (mode == 1) {
                            val a = am[ab + x].toInt() and 0xFF
                            yo[ob + x] = ((a * ys + (255 - a) * gY) / 255).toByte()
                        } else {
                            yo[ob + x] = ys.toByte()
                            val a = am[ab + x].toInt() and 0xFF
                            yo[ob + tw + x] = (16 + a * 219 / 255).toByte()
                        }
                    }
                }
                val su_ = sU
                val sv_ = sV
                val cwl = tw / 2
                for (r in 0 until ch) {
                    val y = r * 2
                    val uy = ymap[y]
                    val sxBase = sx0 + sxy * uy
                    val syBase = sy0 + syy * uy
                    val ob = r * cw
                    for (c in 0 until cwl) {
                        val ux = xmap[c * 2]
                        val sx = sxBase + sxx * ux
                        val sy = syBase + syx * ux
                        val ui = (sy shr 1) * urs + (sx shr 1) * ups
                        val vi = (sy shr 1) * vrs + (sx shr 1) * vps
                        var u = su_[ui].toInt() and 0xFF
                        var v = sv_[vi].toInt() and 0xFF
                        if (mode == 1) {
                            val i = y * tw + c * 2
                            val a = ((am[i].toInt() and 0xFF) + (am[i + 1].toInt() and 0xFF) +
                                    (am[i + tw].toInt() and 0xFF) + (am[i + tw + 1].toInt() and 0xFF)) shr 2
                            u = (a * u + (255 - a) * gU) / 255
                            v = (a * v + (255 - a) * gV) / 255
                        }
                        uo[ob + c] = u.toByte()
                        vo[ob + c] = v.toByte()
                    }
                    if (mode == 2) {
                        for (c in cwl until cw) {
                            uo[ob + c] = 128.toByte()
                            vo[ob + c] = 128.toByte()
                        }
                    }
                }
            }

            // 3) hand to the encoder
            val idx = nextInput()
            val ei = enc.getInputImage(idx)!!
            val yp = ei.planes[0]
            val yb = yp.buffer
            if (yp.rowStride == ow) {
                yb.position(0)
                yb.put(yo)
            } else {
                for (r in 0 until th) {
                    yb.position(r * yp.rowStride)
                    yb.put(yo, r * ow, ow)
                }
            }
            for (p in 1..2) {
                val pl = ei.planes[p]
                val pb = pl.buffer
                val ps = pl.pixelStride
                val rs = pl.rowStride
                if (mode == 0) {
                    val rowBytes = (cw - 1) * ps + 1
                    for (r in 0 until ch) {
                        pb.position(r * rs)
                        pb.put(chroma128, 0, rowBytes)
                    }
                } else {
                    val src = if (p == 1) uo else vo
                    if (ps == 1) {
                        for (r in 0 until ch) {
                            pb.position(r * rs)
                            pb.put(src, r * cw, cw)
                        }
                    } else {
                        for (r in 0 until ch) {
                            val base = r * rs
                            val sb = r * cw
                            for (c in 0 until cw) pb.put(base + c * ps, src[sb + c])
                        }
                    }
                }
            }
            enc.queueInputBuffer(idx, 0, ow * th * 3 / 2, pts, 0)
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
        ui("Done in %.1f s\n%s, %d frames, %dx%d\n%s".format(secs, prefix, n, ow, th, outFile.path))
    }
}
