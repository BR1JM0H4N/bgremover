package com.example.bgremover

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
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
import java.io.FileOutputStream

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

        val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        val frameCount = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
        val fps = if (frameCount != null && durMs > 0) frameCount * 1000.0 / durMs else 30.0
        val total = (durMs / 1000.0 * fps).toInt()

        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "BGRemover/${System.currentTimeMillis()}"
        )
        outDir.mkdirs()

        val seg = Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE) // temporal smoothing
                .build()
        )

        for (i in 0 until total) {
            val t = (i * 1_000_000.0 / fps).toLong()
            val src = mmr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST) ?: continue
            val mask = Tasks.await(seg.process(InputImage.fromBitmap(src, 0)))
            val w = mask.width
            val h = mask.height
            val s = if (src.width == w && src.height == h) src
                    else Bitmap.createScaledBitmap(src, w, h, true)

            val px = IntArray(w * h)
            s.getPixels(px, 0, w, 0, 0, w, h)
            val fb = mask.buffer.asFloatBuffer()
            for (k in px.indices) {
                val x = ((fb.get(k) - 0.35f) / 0.4f).coerceIn(0f, 1f)
                val a = (x * x * (3f - 2f * x) * 255f).toInt()
                px[k] = (a shl 24) or (px[k] and 0xFFFFFF)
            }
            val out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            FileOutputStream(File(outDir, "%05d.png".format(i))).use {
                out.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            out.recycle()
            if (s !== src) s.recycle()
            src.recycle()
            ui("Frame ${i + 1} / $total")
        }
        mmr.release()
        seg.close()
        ui("Done. PNG frames with alpha saved in:\n${outDir.path}\n\nFPS: %.3f".format(fps))
    }
}
