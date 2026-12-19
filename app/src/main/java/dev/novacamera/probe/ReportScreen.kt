package dev.novacamera.probe

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import org.json.JSONObject

private fun JSONObject.facts(name: String, suffix: String = ""): String {
    val data = optJSONArray(name) ?: return "Unknown"
    return (0 until data.length()).joinToString(" · ") { data.get(it).toString() }
        .ifBlank { "None" } + if (data.length() > 0) suffix else ""
}

private fun JSONObject.status(name: String) = when (
    optJSONObject("features")?.optJSONObject(name)?.optString("status")
) {
    "NATIVE" -> "Listed"
    "UNSUPPORTED" -> "Absent"
    "RESEARCH" -> "Research"
    else -> "Unknown"
}

private fun Context.section(title: String, body: String) = line().apply {
    setPadding(dp(16), dp(14), dp(16), dp(14))
    background = shape(panel, 18)
    item(label(title, 17, mint, true))
    item(label(body, 14, soft), gap = 7)
}

private fun Context.card(c: JSONObject): LinearLayout {
    val kind = if (c.optBoolean("listed")) c.optString("facing", "Camera") else "Physical member"
    val title = kind + "  ·  ID " + c.optString("cameraId") + "  ·  " + c.optString("level", "Unknown")
    val extensions = c.optJSONArray("extensions")
    val ext = extensions?.let { arr ->
        (0 until arr.length()).joinToString(", ") { arr.getJSONObject(it).getString("mode") }.ifEmpty { "None reported" }
    } ?: "Unknown"
    return section(title, buildString {
        if (c.optString("status") != "READ") appendLine("Some metadata was unavailable.")
        appendLine("Focal lengths   " + c.facts("focalLengthsMm", " mm"))
        appendLine("Sensor   " + if (c.isNull("sensorPixels")) "Unknown" else c.optString("sensorPixels"))
        if (c.optJSONArray("physicalIds")?.length() ?: 0 > 0) appendLine("Physical IDs   " + c.facts("physicalIds"))
        appendLine("Zoom range   " + c.facts("zoomRatio", "×"))
        appendLine("ISO   " + c.facts("iso"))
        appendLine("RAW   " + c.status("raw") + "     Ultra HDR JPEG   " + c.status("jpegR"))
        appendLine("Manual sensor   " + c.status("manualSensor") + "     OIS   " + c.status("ois"))
        append("Extensions   $ext")
    })
}

internal fun Context.reportPage(
    report: Inventory, runs: List<Run>, json: String, close: () -> Unit,
    save: () -> Unit, share: () -> Unit, rescan: () -> Unit
) = page().apply {
    item(line(true).apply {
        item(label("Camera report", 22, bold = true), 0, WRAP, 1f)
        item(action("Back", block = close), WRAP)
    })
    val content = line()
    val info = listOfNotNull(report.model, report.soc, "API ${report.api}").joinToString("  ·  ")
    content.item(label(info, 14, soft), gap = 12)
    val observed = runs.asReversed().take(6).joinToString("\n") { run ->
        val outcome = when {
            run.error != null -> run.error.replace('_', ' ').lowercase()
            run.savedMs != null -> "Saved in ${run.savedMs} ms · still lens ${run.stillResult?.physicalId ?: "unknown"}"
            run.zoomSample != null -> "${run.zoomSample.zoom}× · preview lens ${run.zoomSample.physicalId ?: "unknown"}"
            else -> "Preview started in ${run.previewMs} ms"
        }
        "Camera ${run.camera}   $outcome"
    }
    content.item(section("Observed this session", observed.ifEmpty { "No preview or photo observed yet." }), gap = 14)
    content.item(label("Reported by Android", 20, bold = true), gap = 22)
    content.item(label("Listed features still need testing. A physical member may share a camera with other lenses.", 14, soft), gap = 5)
    if (report.scanError != null) content.item(label("Camera scan incomplete. Check camera access and rescan."), gap = 10)
    report.cameras.forEach { content.item(card(it), gap = 10) }
    content.item(action("Rescan cameras", block = rescan), gap = 12)
    content.item(label("Export includes camera specifications, model details and test results. It excludes photos, locations and filenames. Share it privately.", 14, soft), gap = 16)
    val code = label("", 12, soft).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        visibility = View.GONE
    }
    lateinit var toggle: android.widget.Button
    toggle = action("Review JSON") {
        val opening = code.visibility != View.VISIBLE
        code.text = if (opening) json else ""
        code.visibility = if (opening) View.VISIBLE else View.GONE
        toggle.text = if (opening) "Hide JSON" else "Review JSON"
    }
    content.item(toggle, gap = 10)
    content.item(code, gap = 10)
    item(scroll(content), MATCH, 0, 1f, 6)
    item(line(true).apply {
        gravity = Gravity.CENTER
        item(action("Save JSON", block = save), 0, WRAP, 1f)
        item(action("Share JSON", true, share), 0, WRAP, 1f, 10)
    }, gap = 10)
}
