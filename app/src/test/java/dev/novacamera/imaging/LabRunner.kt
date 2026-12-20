package dev.novacamera.imaging

import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Research harness, not a unit test: renders lab-format RAW files (tools/lab/export_dng.py) with
 * the production renderer. Skipped unless NOVA_LAB_JOBS points to a jobs file whose lines are
 * "<input base> <output .rgb> <params json>". Used to benchmark against public datasets.
 */
class LabRunner {
    @Test fun run() {
        val jobs = System.getenv("NOVA_LAB_JOBS")
        assumeTrue("set NOVA_LAB_JOBS to run lab renders", jobs != null)
        for (line in File(jobs!!).readLines().filter { it.isNotBlank() }) {
            val parts = line.split(" ", limit = 3)
            if (parts[0].endsWith(".rgb")) { finish(parts); continue }
            val (raw, meta) = load(parts[0])
            val o = if (parts.size > 2) JSONObject(parts[2]) else JSONObject()
            val params = RenderParams(
                exposureGain = if (o.has("exposureGain")) o.getDouble("exposureGain").toFloat() else null,
                localStrength = o.optDouble("localStrength", 0.6).toFloat(),
                baseRange = o.optDouble("baseRange", 3.2).toFloat(),
                detail = o.optDouble("detail", 1.5).toFloat(),
                sharpen = o.optDouble("sharpen", 0.35).toFloat(),
                lumaDenoise = o.optDouble("lumaDenoise", 1.0).toFloat(),
                denoiseK = o.optDouble("denoiseK", 4.0).toFloat(),
                chromaK = o.optDouble("chromaK", 1.0).toFloat(),
                chromaDenoise = o.optDouble("chromaDenoise", 1.0).toFloat(),
                saturation = o.optDouble("saturation", 1.3).toFloat(),
                contrast = o.optDouble("contrast", 1.0).toFloat(),
                targetKey = o.optDouble("targetKey", 0.12).toFloat(),
                output = if (o.optString("output") == "srgb") OutputSpace.SRGB else OutputSpace.DISPLAY_P3
            )
            val m = if (o.optBoolean("noShading")) meta.copy(shading = null) else meta
            val t0 = System.nanoTime()
            val out = RawPipeline.render(raw, m, params)
            val ms = (System.nanoTime() - t0) / 1_000_000
            // Android unit tests have no java.desktop, so write raw RGB8; tools/lab converts to PNG.
            val buf = ByteArray(out.argb.size * 3)
            for (i in out.argb.indices) {
                val c = out.argb[i]
                buf[3 * i] = (c shr 16).toByte(); buf[3 * i + 1] = (c shr 8).toByte(); buf[3 * i + 2] = c.toByte()
            }
            File(parts[1]).writeBytes(buf)
            File(parts[1] + ".json").writeText(JSONObject().put("width", out.width).put("height", out.height).put("ms", (System.nanoTime() - t0) / 1_000_000).toString())
            println("LAB ${parts[1]} ${ms}ms ${out.timingsMs}")
        }
    }

    /** Finishing job: input is an 8-bit sRGB .rgb (+ .json size), e.g. an ISP JPEG decoded by tools/lab. */
    private fun finish(parts: List<String>) {
        val meta = JSONObject(File(parts[0] + ".json").readText())
        val w = meta.getInt("width"); val h = meta.getInt("height")
        val bytes = File(parts[0]).readBytes()
        val img = ArgbImage(w, h, IntArray(w * h) { i ->
            (0xFF shl 24) or ((bytes[3 * i].toInt() and 255) shl 16) or ((bytes[3 * i + 1].toInt() and 255) shl 8) or (bytes[3 * i + 2].toInt() and 255)
        })
        val o = if (parts.size > 2) JSONObject(parts[2]) else JSONObject()
        val out = ArgbImage(w, h)
        val res = Finisher.process(img, null, FinishParams(style = Style.parse(o.optString("style", "NATURAL")),
            hdrStrength = o.optDouble("hdrStrength", 0.7).toFloat()), out)
        val buf = ByteArray(w * h * 3)
        for (i in out.pixels.indices) { val c = out.pixels[i]; buf[3 * i] = (c shr 16).toByte(); buf[3 * i + 1] = (c shr 8).toByte(); buf[3 * i + 2] = c.toByte() }
        File(parts[1]).writeBytes(buf)
        File(parts[1] + ".json").writeText(JSONObject().put("width", w).put("height", h).toString())
        println("FINISH ${parts[1]} dr=${res.dynamicRangeStops} compress=${res.compress} ${res.timingsMs}")
    }

    private fun mat(a: org.json.JSONArray?) = a?.let { arr -> Mat3(DoubleArray(9) { arr.getDouble(it) }) }

    private fun load(base: String): Pair<RawFrame, RawMetadata> {
        val j = JSONObject(File("$base.json").readText())
        val w = j.getInt("width"); val h = j.getInt("height")
        val bytes = File("$base.bin").readBytes()
        val data = ShortArray(w * h)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(data)
        val black = j.getJSONArray("black").let { b -> FloatArray(4) { b.getDouble(it).toFloat() } }
        val raw = RawFrame(w, h, Cfa.fromCamera2(j.getInt("cfa")), data, black, j.getDouble("white").toFloat())
        val cal = ColorCalibration(
            mat(j.getJSONArray("cm1"))!!, mat(j.getJSONArray("cm2"))!!,
            mat(j.optJSONArray("fm1")), mat(j.optJSONArray("fm2")),
            mat(j.optJSONArray("cc1")) ?: Mat3.IDENTITY, mat(j.optJSONArray("cc2")) ?: Mat3.IDENTITY,
            illuminantCct(j.getInt("illum1")) ?: 6504.0, illuminantCct(j.getInt("illum2")) ?: 2856.0
        )
        val n = j.getJSONArray("neutral").let { a -> DoubleArray(3) { a.getDouble(it) } }
        val noise = j.optJSONArray("noise")?.let { NoiseModel(it.getDouble(0).toFloat(), it.getDouble(1).toFloat()) }
        val shading = j.optJSONObject("shading")?.let { s ->
            val g = s.getJSONArray("gains")
            ShadingMap(s.getInt("columns"), s.getInt("rows"), FloatArray(g.length()) { g.getDouble(it).toFloat() })
        }
        return raw to RawMetadata(cal, n, noise, shading)
    }
}
