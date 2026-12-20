package dev.novacamera.camera

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

/**
 * Descriptive statistics for a set of measurements, with a two-sided 95 % confidence interval
 * for the mean (Student's t for small samples). Latencies are not normally distributed, so the
 * median and p95 are the headline numbers; the mean CI is reported for comparing modes.
 */
data class Summary(
    val n: Int, val mean: Double, val sd: Double, val median: Double, val p95: Double,
    val min: Double, val max: Double, val ciLow: Double, val ciHigh: Double
) {
    fun json() = JSONObject().apply {
        put("n", n); put("mean", r(mean)); put("sd", r(sd)); put("median", r(median)); put("p95", r(p95))
        put("min", r(min)); put("max", r(max)); put("ci95", JSONArray(listOf(r(ciLow), r(ciHigh))))
    }

    private fun r(v: Double) = Math.round(v * 10.0) / 10.0

    companion object {
        /** Two-sided 95 % Student-t critical values for df = 1..30; normal beyond. */
        private val T95 = doubleArrayOf(
            12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
            2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
            2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042
        )

        fun t95(df: Int) = if (df < 1) Double.NaN else if (df <= T95.size) T95[df - 1] else 1.96

        /** Nearest-rank percentile on sorted data. */
        fun percentile(sorted: List<Double>, p: Double): Double {
            require(sorted.isNotEmpty())
            val rank = kotlin.math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }

        fun of(values: Collection<Double>): Summary? {
            val xs = values.filter { it.isFinite() }.sorted()
            if (xs.isEmpty()) return null
            val n = xs.size
            val mean = xs.sum() / n
            // Two-pass variance for numerical stability.
            val sd = if (n > 1) sqrt(xs.sumOf { (it - mean) * (it - mean) } / (n - 1)) else 0.0
            val half = if (n > 1) t95(n - 1) * sd / sqrt(n.toDouble()) else 0.0
            return Summary(n, mean, sd, percentile(xs, 50.0), percentile(xs, 95.0), xs.first(), xs.last(),
                mean - half, mean + half)
        }
    }
}

/** One photo attempt, measured on the device. No file names, location or pixels. */
data class CaptureRecord(
    val mode: String,
    val ultraHdr: Boolean,
    val zoom: Float?,
    val physicalId: String?,
    val cropFactor: Float?,
    val focalMm: Float?,
    val iso: Int?,
    val exposureNs: Long?,
    val afState: Int?,
    val focusDiopters: Float?,
    /** Press → start of sensor exposure (SENSOR_TIMESTAMP, REALTIME clock). True shutter lag. */
    val pressToExposureMs: Double?,
    /** Press → CameraX onCaptureStarted callback (includes callback scheduling). */
    val pressToStartedMs: Long?,
    /** Press → file committed to MediaStore (processing + encoding + I/O). */
    val pressToSavedMs: Long?,
    val thermal: Int?,
    val error: String?
) {
    val failed get() = error != null

    fun json() = JSONObject().apply {
        put("mode", mode); put("ultraHdr", ultraHdr)
        opt("zoom", zoom); opt("physicalId", physicalId); opt("cropFactor", cropFactor); opt("focalMm", focalMm)
        opt("iso", iso); opt("exposureNs", exposureNs); opt("afState", afState); opt("focusDiopters", focusDiopters)
        opt("pressToExposureMs", pressToExposureMs?.let { Math.round(it * 10) / 10.0 })
        opt("pressToStartedMs", pressToStartedMs); opt("pressToSavedMs", pressToSavedMs)
        opt("thermalStatus", thermal); opt("error", error)
    }

    private fun JSONObject.opt(name: String, value: Any?) {
        if (value != null) put(name, if (value is Float) value.toDouble() else value)
    }
}

/** In-memory session log with per-mode summaries; bounded to avoid unbounded growth. */
class CaptureSession(private val capacity: Int = 500) {
    private val records = ArrayDeque<CaptureRecord>()

    @Synchronized fun add(record: CaptureRecord) {
        records.addLast(record)
        while (records.size > capacity) records.removeFirst()
    }

    @Synchronized fun all(): List<CaptureRecord> = records.toList()

    data class ModeReport(
        val mode: String, val attempts: Int, val failures: Int,
        val shutterLag: Summary?, val started: Summary?, val saved: Summary?
    ) {
        val failureRate get() = if (attempts == 0) 0.0 else failures.toDouble() / attempts
    }

    fun report(): List<ModeReport> = all().groupBy { it.mode + if (it.ultraHdr) " + Ultra HDR" else "" }
        .map { (mode, list) ->
            val ok = list.filterNot { it.failed }
            ModeReport(
                mode, list.size, list.count { it.failed },
                Summary.of(ok.mapNotNull { it.pressToExposureMs }),
                Summary.of(ok.mapNotNull { it.pressToStartedMs?.toDouble() }),
                Summary.of(ok.mapNotNull { it.pressToSavedMs?.toDouble() })
            )
        }

    fun export(appVersion: String, device: JSONObject): String = JSONObject().apply {
        put("schema", "nova-capture-session/1")
        put("appVersion", appVersion)
        put("device", device)
        put("summaries", JSONArray(report().map { r ->
            JSONObject().apply {
                put("mode", r.mode); put("attempts", r.attempts); put("failures", r.failures)
                put("failureRate", Math.round(r.failureRate * 1000) / 1000.0)
                r.shutterLag?.let { put("pressToExposureMs", it.json()) }
                r.started?.let { put("pressToStartedMs", it.json()) }
                r.saved?.let { put("pressToSavedMs", it.json()) }
            }
        }))
        put("captures", JSONArray(all().map { it.json() }))
    }.toString(2)
}
