package dev.novacamera.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Gainmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import dev.novacamera.imaging.FinishParams
import dev.novacamera.imaging.FinishResult
import dev.novacamera.imaging.Finisher
import dev.novacamera.imaging.GainMapData
import dev.novacamera.imaging.PixelSink
import dev.novacamera.imaging.PixelSource
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Integrated computational finishing for every photo: decode the ISP output (with its Ultra HDR
 * gain map), run the Nova finishing engine, re-attach a gain map, keep EXIF, save to MediaStore.
 *
 * Reliability rules: one background worker (bounded memory: ~3 × 48 MB at 12 MP); when the queue is
 * already busy, or anything throws, the untouched camera JPEG is saved instead — a shot is never lost.
 */
class NovaProcessor(private val context: Context) {
    data class Job(
        val bytes: ByteArray, val rotationDegrees: Int, val params: FinishParams?,
        val name: String, val modeLabel: String
    )

    data class Outcome(
        val uri: Uri?, val processed: Boolean, val hdr: Boolean, val dynamicRangeStops: Float?,
        val processMs: Long, val error: String?
    )

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "nova-finish").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val pending = AtomicInteger(0)

    val busy get() = pending.get() > 0

    fun submit(job: Job, onDone: (Outcome) -> Unit) {
        // Backpressure: process at most one queued photo; extra shots are saved as captured.
        val process = job.params != null && pending.get() < MAX_QUEUE
        pending.incrementAndGet()
        worker.execute {
            val outcome = try {
                if (process) runCatching { finish(job) }.getOrElse { saveRaw(job, "FINISH_${it.javaClass.simpleName}") }
                else saveRaw(job, if (job.params == null) null else "QUEUE_FULL")
            } catch (e: Throwable) {
                Outcome(null, false, false, null, 0, "SAVE_${e.javaClass.simpleName}")
            } finally {
                pending.decrementAndGet()
            }
            onDone(outcome)
        }
    }

    private fun finish(job: Job): Outcome {
        val start = SystemClock.elapsedRealtime()
        val opts = BitmapFactory.Options().apply { inMutable = false; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val src = BitmapFactory.decodeByteArray(job.bytes, 0, job.bytes.size, opts) ?: return saveRaw(job, "DECODE_FAILED")
        val gain = if (Build.VERSION.SDK_INT >= 34) readGainmap(src) else null
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888, false,
            src.colorSpace ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
        val result: FinishResult = Finisher.process(BitmapSource(src), gain, job.params!!, BitmapSink(out))
        src.recycle()
        if (Build.VERSION.SDK_INT >= 34) result.gainMap?.let { writeGainmap(out, it) }
        val tmp = File.createTempFile("nova-", ".jpg", context.cacheDir)
        try {
            tmp.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            out.recycle()
            copyExif(job.bytes, tmp, job.rotationDegrees, job.modeLabel)
            val uri = insert(job.name, tmp.readBytes())
            return Outcome(uri, true, result.hdrInput, result.dynamicRangeStops, SystemClock.elapsedRealtime() - start, null)
        } finally {
            tmp.delete()
        }
    }

    /** Saves the camera's own JPEG (with orientation), used for fallbacks and unprocessed modes. */
    private fun saveRaw(job: Job, reason: String?): Outcome {
        val tmp = File.createTempFile("nova-", ".jpg", context.cacheDir)
        try {
            tmp.writeBytes(job.bytes)
            runCatching {
                ExifInterface(tmp.absolutePath).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, orientationTag(job.rotationDegrees).toString())
                    saveAttributes()
                }
            }
            return Outcome(insert(job.name, tmp.readBytes()), false, false, null, 0, reason)
        } finally {
            tmp.delete()
        }
    }

    private fun insert(name: String, data: ByteArray): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/NovaCamera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { it.write(data) } ?: error("no stream")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    /** Carries the capture EXIF (exposure, ISO, lens, time) over; pixels stay unrotated + tag. */
    private fun copyExif(original: ByteArray, target: File, rotation: Int, mode: String) {
        runCatching {
            val src = ExifInterface(ByteArrayInputStream(original))
            val dst = ExifInterface(target.absolutePath)
            for (tag in EXIF_TAGS) src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientationTag(rotation).toString())
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "NovaCamera ($mode, Nova finishing)")
            dst.saveAttributes()
        }
    }

    @RequiresApi(34)
    private fun readGainmap(bitmap: Bitmap): GainMapData? {
        if (!bitmap.hasGainmap()) return null
        val gm = bitmap.gainmap ?: return null
        val contents = gm.gainmapContents
        val w = contents.width; val h = contents.height
        val px = IntArray(w * h)
        val single = contents.config == Bitmap.Config.ALPHA_8
        if (single) {
            // ALPHA_8 exposes its value through the alpha channel of getPixels().
            contents.getPixels(px, 0, w, 0, 0, w, h)
            return GainMapData(w, h, 1, FloatArray(w * h) { ((px[it] ushr 24) and 255) / 255f },
                gm.ratioMin, gm.ratioMax, gm.gamma, gm.epsilonSdr, gm.epsilonHdr)
        }
        contents.getPixels(px, 0, w, 0, 0, w, h)
        val data = FloatArray(w * h * 3)
        for (i in 0 until w * h) {
            data[3 * i] = ((px[i] shr 16) and 255) / 255f; data[3 * i + 1] = ((px[i] shr 8) and 255) / 255f; data[3 * i + 2] = (px[i] and 255) / 255f
        }
        return GainMapData(w, h, 3, data, gm.ratioMin, gm.ratioMax, gm.gamma, gm.epsilonSdr, gm.epsilonHdr)
    }

    @RequiresApi(34)
    private fun writeGainmap(target: Bitmap, g: GainMapData) {
        val alpha = Bitmap.createBitmap(g.width, g.height, Bitmap.Config.ALPHA_8)
        val px = IntArray(g.width * g.height) { ((g.data[it * g.channels] * 255f + 0.5f).toInt().coerceIn(0, 255)) shl 24 }
        alpha.setPixels(px, 0, g.width, 0, 0, g.width, g.height)
        val gm = Gainmap(alpha).apply {
            setRatioMin(g.ratioMin[0], g.ratioMin[1], g.ratioMin[2])
            setRatioMax(g.ratioMax[0], g.ratioMax[1], g.ratioMax[2])
            setGamma(g.gamma[0], g.gamma[1], g.gamma[2])
            setEpsilonSdr(g.epsilonSdr[0], g.epsilonSdr[1], g.epsilonSdr[2])
            setEpsilonHdr(g.epsilonHdr[0], g.epsilonHdr[1], g.epsilonHdr[2])
            displayRatioForFullHdr = g.ratioMax.max().coerceAtLeast(1.01f)
            minDisplayRatioForHdrTransition = 1f
        }
        target.gainmap = gm
    }

    fun shutdown() = worker.shutdown()

    private class BitmapSource(private val b: Bitmap) : PixelSource {
        override val width = b.width
        override val height = b.height
        override fun read(x: Int, y: Int, w: Int, h: Int, dst: IntArray) = b.getPixels(dst, 0, w, x, y, w, h)
    }

    private class BitmapSink(private val b: Bitmap) : PixelSink {
        override fun write(x: Int, y: Int, w: Int, h: Int, src: IntArray) = b.setPixels(src, 0, w, x, y, w, h)
    }

    companion object {
        const val MAX_QUEUE = 2
        const val JPEG_QUALITY = 95
        private val EXIF_TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_FLASH, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DIGITAL_ZOOM_RATIO
        )

        fun orientationTag(rotation: Int) = when (((rotation % 360) + 360) % 360) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
    }
}
