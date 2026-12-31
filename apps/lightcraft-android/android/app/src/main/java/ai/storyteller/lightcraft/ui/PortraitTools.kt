package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.R
import ai.storyteller.lightcraft.core.MaskInfo
import ai.storyteller.lightcraft.core.ViewGeometry
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

// ------------------------------------------------------------------ shared pieces

/** A face the built-in face landmarks found (engine `faces.find`): its eyes, in the photo's coordinates (0..1, upright, uncropped). */
class FoundFace(val right: Pair<Double, Double>, val left: Pair<Double, Double>)

/** The active photo's faces, found by the engine off the main thread (none on failure). */
suspend fun findFaces(vm: AppViewModel): List<FoundFace> {
    val json = vm.engineRead { JSONObject(execute("faces.find", "{}")) } ?: return emptyList()
    val faces = json.optJSONArray("faces") ?: return emptyList()
    return (0 until faces.length()).mapNotNull { i ->
        val eyes = faces.optJSONObject(i)?.optJSONArray("eyes") ?: return@mapNotNull null
        val at = { k: Int -> eyes.optJSONArray(k)?.let { it.optDouble(0) to it.optDouble(1) } }
        val r = at(0) ?: return@mapNotNull null
        val l = at(1) ?: return@mapNotNull null
        FoundFace(r, l)
    }
}

/** View image pixels ↔ the photo's coordinates (0..1, turned as it is), and sizes as fractions of its long edge. */
class ImageMap(private val g: ViewGeometry, imageW: Int, imageH: Int) {
    private val map = ViewMap(g, Rect(0f, 0f, imageW.toFloat(), imageH.toFloat()))
    private val long = max(g.width, g.height)

    fun photo(p: Offset): Pair<Double, Double> = map.photo(p)

    fun image(x: Double, y: Double): Offset = map.screen(x, y)

    /** A length in view image pixels as a fraction of the photo's long edge. */
    fun size(px: Float): Double = px / map.scale / long

    /** A fraction of the photo's long edge in view image pixels. */
    fun pixels(size: Double): Float = map.radius(size)
}

/** Screen ↔ view image pixels, for an overlay covering the photo view. */
private fun screenToImage(p: Offset, view: IntSize, image: IntSize): Offset {
    val r = fittedRect(view, image)
    if (r.width <= 0f) return p
    return Offset((p.x - r.left) / r.width * image.width, (p.y - r.top) / r.height * image.height)
}

private fun imageToScreen(p: Offset, view: IntSize, image: IntSize): Offset {
    val r = fittedRect(view, image)
    return Offset(r.left + p.x / image.width * r.width, r.top + p.y / image.height * r.height)
}

private fun imageScale(view: IntSize, image: IntSize): Float = fittedRect(view, image).width / image.width.coerceAtLeast(1)

/**
 * The touches of a tool's zone on the photo: a tap, or a gesture of one or two fingers (moved by the
 * centroid's [pan], scaled by [zoom], turned by [rotation] degrees), with its start and end.
 */
private suspend fun PointerInputScope.zoneGestures(
    onTap: (Offset) -> Unit,
    onStart: (Offset) -> Unit,
    onMove: (pan: Offset, zoom: Float, rotation: Float) -> Unit,
    onEnd: () -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var moved = false
        var total = Offset.Zero
        val slop = viewConfiguration.touchSlop
        while (true) {
            val ev = awaitPointerEvent()
            val pressed = ev.changes.filter { it.pressed }
            if (pressed.isEmpty()) break
            val pan = ev.calculatePan()
            val zoom = ev.calculateZoom()
            val rotation = ev.calculateRotation()
            total += pan
            if (!moved && (total.getDistance() > slop || zoom != 1f || pressed.size > 1)) {
                moved = true
                onStart(ev.calculateCentroid(useCurrent = false).takeIf { it != Offset.Unspecified } ?: down.position)
            }
            if (moved) {
                onMove(pan, zoom, rotation)
                ev.changes.forEach { if (it.positionChange() != Offset.Zero) it.consume() }
            }
        }
        if (moved) onEnd() else onTap(down.position)
    }
}

/** A chip of the tool's extras (detect, delete, the zone's shape…). */
@Composable
fun ToolChip(label: String, on: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        label,
        color = if (!enabled) Lc.panelTextDim else if (on) Color.White else Lc.panelText,
        fontFamily = Inter,
        fontSize = 13.sp,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (on) Lc.primary else Color.Transparent)
            .border(1.dp, if (on) Lc.primary else Lc.panelButtonBorder, RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

@Composable
private fun ChipRow(content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    LazyRow(Modifier.fillMaxWidth().height(44.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = content)
}

/** A short line telling what a tap on the photo does. */
@Composable
private fun Hint(text: String) {
    Text(text, color = Lc.panelTextSoft, fontFamily = Inter, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp), maxLines = 2)
}

/** Every local adjustment at 0, so a new mask starts clean (the engine may give it the kind's last effect). */
private fun zeroAdjust(): JSONObject = JSONObject().apply {
    listOf("exposure", "contrast", "highlights", "shadows", "whites", "blacks", "temp", "tint", "texture", "clarity", "dehaze", "hue", "saturation", "sharpness", "noise", "moire", "defringe").forEach { put(it, 0.0) }
}

private fun JSONObject.num(k: String) = optDouble(k, 0.0).takeIf { !it.isNaN() } ?: 0.0

private fun MaskInfo.adjustJson(): JSONObject = runCatching { JSONObject(adjust) }.getOrDefault(JSONObject())

private fun MaskInfo.shapeJson(): JSONObject = runCatching { JSONObject(shape) }.getOrDefault(JSONObject())

/** The masks of [ed]'s photo a tool made, kept by id in the app's preferences under [key]. */
private fun AppViewModel.toolMaskIds(ed: EditorState, key: String): List<UInt> =
    prefsGet("$key:${ed.photoId}")?.split(',')?.mapNotNull { it.toUIntOrNull() } ?: emptyList()

private fun AppViewModel.setToolMaskIds(ed: EditorState, key: String, ids: List<UInt>) = prefsPut("$key:${ed.photoId}", ids.joinToString(","))

/** A radial shape for `mask.update` / `mask.add`, from an existing one with a new centre and radii. */
private fun radial(shape: JSONObject, x: Double, y: Double, rx: Double, ry: Double, feather: Double? = null): JSONObject =
    JSONObject(shape.toString()).put("kind", "radial").put("center", JSONObject().put("x", x).put("y", y)).put("rx", rx).put("ry", ry).also { s -> feather?.let { s.put("feather", it) } }

// ------------------------------------------------------------------ red eye

/** A red eye correction, as the engine keeps it (`red_eye` in the settings; read only: the engine's commands change them). */
data class RedEyeSpot(
    val x: Double,
    val y: Double,
    val rx: Double,
    val darken: Double,
    val pupilSize: Double,
    val feather: Double,
    val enabled: Boolean,
    val manual: Boolean,
) {
    companion object {
        fun of(o: JSONObject): RedEyeSpot {
            val c = o.opt("center")
            val (x, y) = when (c) {
                is JSONObject -> c.num("x") to c.num("y")
                is JSONArray -> c.optDouble(0, 0.5) to c.optDouble(1, 0.5)
                else -> 0.5 to 0.5
            }
            return RedEyeSpot(
                x, y, max(o.num("rx"), o.num("ry")), o.optDouble("darken", 45.0), o.optDouble("pupil_size", 50.0), o.optDouble("feather", 50.0),
                o.optBoolean("enabled", true), o.optBoolean("manual", false),
            )
        }
    }
}

/** What the red eye search sees (`redeye.diagnose`), for the diagnostic view: on the screen only, never kept. */
data class RedEyeDiagnosis(val json: JSONObject)

@Stable
class RedEyeState {
    var eyes by mutableStateOf<List<RedEyeSpot>>(emptyList())
    var busy by mutableStateOf(false)
    var diagnosis by mutableStateOf<RedEyeDiagnosis?>(null)

    /** The last tap (the photo's coordinates) and the radius searched round it, for the diagnostic view. */
    var tap by mutableStateOf<Triple<Double, Double, Double>?>(null)
}

/**
 * Red eye, by the reference method (`redeye_reference.py`, ported to the engine as it is): "Auto" finds and
 * corrects every red pupil of the photo at once, at full resolution; the built-in face landmarks, when they find
 * a face, only check that each pupil is in an eye. A tap on a missed eye searches a red pupil round the point; a
 * tap on a corrected eye turns its correction off (and on again). Darken, pupil size (±15 % on the mask) and edge
 * softness apply to every correction; the colours are replaced on the GPU at the very end of the rendering. With
 * the diagnostic view (Preferences), each mask's outline, its search circle and the redness before and after.
 */
object RedEyeTool : CustomTool {
    private fun state(ed: EditorState) = (ed.toolState as? RedEyeState) ?: RedEyeState().also { ed.toolState = it }

    override val hasOverlay = true

    override fun open(vm: AppViewModel, ed: EditorState) {
        val st = RedEyeState()
        ed.toolState = st
        vm.launch {
            load(vm, ed)
            if (st.eyes.isEmpty()) auto(vm, ed)
        }
    }

    /** The corrections read back, and what the search sees when the diagnostic view is on. */
    private suspend fun load(vm: AppViewModel, ed: EditorState) {
        val st = state(ed)
        val json = vm.engineRead { JSONObject(execute("develop.get", "{}")) } ?: return
        val settings = json.optJSONObject("settings") ?: json
        val list = settings.optJSONArray("red_eye") ?: JSONArray()
        st.eyes = (0 until list.length()).mapNotNull { list.optJSONObject(it)?.let(RedEyeSpot::of) }
        st.diagnosis = if (vm.showRedEyeDiagnostic) vm.engineRead { RedEyeDiagnosis(JSONObject(execute("redeye.diagnose", "{}"))) } else null
    }

    /** Every red eye at once (`redeye.auto`). */
    private fun auto(vm: AppViewModel, ed: EditorState) {
        val st = state(ed)
        if (st.busy) return
        st.busy = true
        st.tap = null
        var result: JSONObject? = null
        vm.toolEdit(after = {
            st.busy = false
            val r = result
            vm.launch { load(vm, ed) }
            when {
                r == null -> vm.tell(tr(R.string.something_went_wrong))
                r.optInt("corrected") == 0 -> vm.tell(tr(R.string.no_red_eye_found))
                else -> vm.tell(tr(R.string.red_eyes_fixed, r.optInt("corrected").toString(), (r.optJSONObject("ms")?.optDouble("total") ?: 0.0).roundToInt().toString()))
            }
        }) { s ->
            result = runCatching { JSONObject(s.execute("redeye.auto", "{}")) }.getOrNull()
        }
    }

    /** A tap at `(x, y)` (upright uncropped photo, 0..1): a corrected eye on/off, or a red pupil searched round it (`redeye.at`). */
    private fun tapAt(vm: AppViewModel, ed: EditorState, x: Double, y: Double) {
        val st = state(ed)
        if (st.busy) return
        st.busy = true
        var result: JSONObject? = null
        vm.toolEdit(after = {
            st.busy = false
            val r = result
            st.tap = r?.optDouble("searchRadius")?.takeIf { !it.isNaN() }?.let { Triple(x, y, it) }
            vm.launch { load(vm, ed) }
            when (r?.optString("action")) {
                "added" -> Unit
                "toggled" -> vm.tell(tr(if (r.optBoolean("enabled")) R.string.red_eye_on else R.string.red_eye_off))
                null -> vm.tell(tr(R.string.something_went_wrong))
                else -> vm.tell(tr(R.string.no_red_eye_here))
            }
        }) { s ->
            result = runCatching { JSONObject(s.execute("redeye.at", JSONObject().put("point", JSONArray().put(x).put(y)).toString())) }.getOrNull()
        }
    }

    /** A slider on every correction (`redeye.adjust`), live while it moves. */
    private fun adjust(vm: AppViewModel, ed: EditorState, key: String, v: Double) {
        val st = state(ed)
        st.eyes = st.eyes.map {
            when (key) {
                "darken" -> it.copy(darken = v)
                "pupilSize" -> it.copy(pupilSize = v)
                else -> it.copy(feather = v)
            }
        }
        vm.liveEdit("redeye", "Red Eye") { execute("redeye.adjust", JSONObject().put(key, v).toString()) }
    }

    private fun done(vm: AppViewModel, ed: EditorState) = vm.liveDone { vm.launch { load(vm, ed) } }

    override fun params(vm: AppViewModel, ed: EditorState): List<PanelParam> {
        val st = state(ed)
        val e = st.eyes.firstOrNull()
        fun slider(id: String, key: String, label: String, value: Double, default: Double) = PanelParam(
            id, label, virtualControl(id, label, value, 0.0, 100.0, default, track = ai.storyteller.lightcraft.core.SliderTrack.Plain),
            change = { v -> adjust(vm, ed, key, v) }, finish = { done(vm, ed) },
            reset = { adjust(vm, ed, key, default); done(vm, ed) },
        )
        if (st.eyes.isEmpty()) return emptyList()
        return listOf(
            slider("re.darken", "darken", tr(R.string.red_eye_darken), e?.darken ?: 45.0, 45.0),
            slider("re.size", "pupilSize", tr(R.string.red_eye_pupil_size), e?.pupilSize ?: 50.0, 50.0),
            slider("re.feather", "feather", tr(R.string.red_eye_softness), e?.feather ?: 50.0, 50.0),
        )
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        val st = state(ed)
        Hint(if (st.busy) tr(R.string.red_eye_searching) else tr(R.string.red_eye_hint))
        ChipRow {
            item { ToolChip(tr(R.string.red_eye_auto), enabled = !st.busy) { auto(vm, ed) } }
        }
    }

    @Composable
    override fun Overlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
        val st = state(ed)
        val map = ImageMap(geometry, imageSize.width, imageSize.height)
        val diagnosis = st.diagnosis?.json?.takeIf { vm.showRedEyeDiagnostic }
        val measurer = rememberTextMeasurer()
        Canvas(
            modifier.pointerInput(geometry, imageSize) {
                zoneGestures(
                    onTap = { p ->
                        val view = IntSize(size.width, size.height)
                        val (x, y) = map.photo(screenToImage(p, view, imageSize))
                        tapAt(vm, ed, x, y)
                    },
                    onStart = {},
                    onMove = { _, _, _ -> },
                    onEnd = {},
                )
            },
        ) {
            val view = IntSize(size.width.roundToInt(), size.height.roundToInt())
            val k = imageScale(view, imageSize)
            fun at(x: Double, y: Double) = imageToScreen(map.image(x, y), view, imageSize)
            val thin = 1.5.dp.toPx()
            if (diagnosis == null) {
                // each correction circled; a dashed circle for one turned off
                st.eyes.forEach { e ->
                    val c = at(e.x, e.y)
                    val r = map.pixels(e.rx) * k * 1.35f + 4.dp.toPx()
                    val dash = if (e.enabled) null else PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
                    drawCircle(Color.Black.copy(alpha = 0.4f), r, c, style = Stroke(3.dp.toPx(), pathEffect = dash))
                    drawCircle(Color.White, r, c, style = Stroke(thin, pathEffect = dash))
                }
                return@Canvas
            }
            // the diagnostic view: the face landmarks' eyes (magenta), each correction's search circle (yellow,
            // dashed when off) and its mask's outline (green), the radius a tap searched (cyan), the redness
            val px = { r: Double -> map.pixels(r) * k }
            val faceEyes = diagnosis.optJSONArray("faceEyes") ?: JSONArray()
            for (i in 0 until faceEyes.length()) {
                val f = faceEyes.optJSONObject(i) ?: continue
                val c = f.optJSONArray("center") ?: continue
                drawCircle(Color(0xFFFF4FD8), px(f.num("r")), at(c.optDouble(0), c.optDouble(1)), style = Stroke(thin))
            }
            val corrections = diagnosis.optJSONArray("corrections") ?: JSONArray()
            for (i in 0 until corrections.length()) {
                val o = corrections.optJSONObject(i) ?: continue
                val c = o.optJSONArray("center") ?: continue
                val mid = at(c.optDouble(0), c.optDouble(1))
                val on = o.optBoolean("enabled", true)
                val dash = if (on) null else PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))
                val circle = px(o.num("circleR"))
                drawCircle(Color.Black.copy(alpha = 0.35f), circle, mid, style = Stroke(3.dp.toPx(), pathEffect = dash))
                drawCircle(Color(0xFFFFE14D), circle, mid, style = Stroke(thin, pathEffect = dash))
                val outline = o.optJSONArray("outline") ?: JSONArray()
                for (j in 0 until outline.length()) {
                    val seg = outline.optJSONArray(j) ?: continue
                    val a = seg.optJSONArray(0) ?: continue
                    val b = seg.optJSONArray(1) ?: continue
                    drawLine(Color(0xFF3CFF6B), at(a.optDouble(0), a.optDouble(1)), at(b.optDouble(0), b.optDouble(1)), strokeWidth = thin)
                }
                val label = "%.2f → %.2f".format(o.num("rednessBefore"), o.num("rednessAfter"))
                val text = measurer.measure(label, TextStyle(color = Color.White, fontSize = 11.sp, background = Color.Black.copy(alpha = 0.55f)))
                drawText(text, topLeft = Offset(mid.x - text.size.width / 2f, mid.y + circle + 3.dp.toPx()))
            }
            st.tap?.let { (x, y, r) -> drawCircle(Color(0xFF4DE1FF), px(r), at(x, y), style = Stroke(thin, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))) }
        }
    }

    override fun applied(vm: AppViewModel, ed: EditorState) = "redEye" in ed.modifiedGroups

    override fun delete(vm: AppViewModel, ed: EditorState) {
        state(ed).eyes = emptyList()
        state(ed).diagnosis = null
        vm.toolEdit(after = vm::refreshStack) { it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("red_eye", JSONArray())).put("label", "Red Eye").toString()) }
    }
}

// ------------------------------------------------------------------ masks a tool makes (points, face, vignette)

/** Reads a tool's masks (by the ids it kept) from [ed]'s masks. */
private fun AppViewModel.ownMasks(ed: EditorState, key: String): List<MaskInfo> {
    val ids = toolMaskIds(ed, key)
    return ids.mapNotNull { id -> ed.masks.firstOrNull { it.id == id } }
}

/** Set local adjustments [values] (key → value) on mask [id], live while a finger moves. */
private fun AppViewModel.adjustLive(tag: String, id: UInt, values: Map<String, Double>) {
    val v = JSONObject().apply { values.forEach { (k, x) -> put(k, x) } }
    liveEdit(tag, "Mask") { execute("mask.adjust", JSONObject().put("id", id.toLong()).put("values", v).toString()) }
}

/** Take a tool's masks off the photo. */
private fun AppViewModel.deleteOwnMasks(ed: EditorState, key: String) {
    val ids = toolMaskIds(ed, key)
    setToolMaskIds(ed, key, emptyList())
    toolEdit(after = { refreshMasks(); refreshStack() }) { s ->
        s.beginAdjustment("Delete Mask")
        try {
            ids.forEach { id -> runCatching { s.execute("mask.delete", JSONObject().put("id", id.toLong()).toString()) } }
        } finally {
            s.endAdjustment()
        }
    }
}

// ------------------------------------------------------------------ control points

@Stable
class PointsState {
    var selected by mutableStateOf<UInt?>(null)
}

/**
 * Control points: a tap sets a point; it adjusts the tones and colours near it that look like the
 * ones under it (a round zone, intersected with the colour range sampled there), the zone's radius
 * pinched. Brightness, contrast, saturation and structure for the point picked; as many points as
 * wanted. Each point is a mask of the engine's, so it stays editable in Masks too.
 */
object ControlPointsTool : CustomTool {
    private const val KEY = "points"
    private fun state(ed: EditorState) = (ed.toolState as? PointsState) ?: PointsState().also { ed.toolState = it }

    override val hasOverlay = true

    override fun open(vm: AppViewModel, ed: EditorState) {
        ed.toolState = PointsState()
        vm.refreshMasks()
    }

    private fun points(vm: AppViewModel, ed: EditorState) = vm.ownMasks(ed, KEY)

    override fun params(vm: AppViewModel, ed: EditorState): List<PanelParam> {
        val st = state(ed)
        val m = points(vm, ed).firstOrNull { it.id == st.selected } ?: points(vm, ed).lastOrNull()
        val a = m?.adjustJson() ?: JSONObject()
        fun param(key: String, labelRes: Int, value: Double, toEngine: (Double) -> Double) = PanelParam(
            "cp.$key", tr(labelRes), virtualControl("cp.$key", tr(labelRes), value, -100.0, 100.0),
            change = { v -> m?.let { vm.adjustLive("cp${it.id}", it.id, mapOf(key to toEngine(v))) } },
            finish = { vm.liveDone { vm.refreshMasks() } },
            reset = { m?.let { vm.adjustLive("cp${it.id}", it.id, mapOf(key to 0.0)); vm.liveDone { vm.refreshMasks() } } },
        )
        return listOf(
            param("exposure", R.string.brightness, a.num("exposure") * 50) { it / 50 },
            param("contrast", R.string.contrast, a.num("contrast")) { it },
            param("saturation", R.string.saturation, a.num("saturation")) { it },
            param("clarity", R.string.tool_structure, a.num("clarity")) { it },
        )
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        val st = state(ed)
        Hint(tr(R.string.points_hint))
        ChipRow {
            item {
                ToolChip(tr(R.string.delete_point), enabled = st.selected != null) {
                    val id = st.selected ?: return@ToolChip
                    st.selected = null
                    vm.setToolMaskIds(ed, KEY, vm.toolMaskIds(ed, KEY) - id)
                    vm.toolEdit(after = { vm.refreshMasks(); vm.refreshStack() }) { it.execute("mask.delete", JSONObject().put("id", id.toLong()).toString()) }
                }
            }
        }
    }

    private fun addPoint(vm: AppViewModel, ed: EditorState, x: Double, y: Double, r: Double) {
        val n = vm.toolMaskIds(ed, KEY).size + 1
        var made: UInt? = null
        vm.toolEdit(after = {
            made?.let { id ->
                vm.setToolMaskIds(ed, KEY, vm.toolMaskIds(ed, KEY) + id)
                state(ed).selected = id
            }
            vm.refreshMasks()
        }) { s ->
            s.beginAdjustment("Control Point")
            try {
                s.execute("mask.add", JSONObject().put("kind", "radial").put("center", JSONArray().put(x).put(y)).put("rx", r).put("ry", r).put("feather", 100.0).put("name", tr(R.string.point_n, "$n")).toString())
                val id = s.selectedMask() ?: return@toolEdit
                made = id
                s.execute("mask.addComponent", JSONObject().put("id", id.toLong()).put("op", "intersect").put("kind", "colorRange").put("hueFirst", true).toString())
                s.execute("mask.sampleColor", JSONObject().put("id", id.toLong()).put("component", 1).put("x", x).put("y", y).toString())
                s.execute("mask.adjust", JSONObject().put("id", id.toLong()).put("values", zeroAdjust()).toString())
            } finally {
                s.endAdjustment()
            }
        }
    }

    @Composable
    override fun Overlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
        val st = state(ed)
        val map = ImageMap(geometry, imageSize.width, imageSize.height)
        val pts = points(vm, ed)
        // the point on the move: its centre and radius as the finger has them (photo coordinates)
        var moving by androidx.compose.runtime.remember { mutableStateOf<Triple<Double, Double, Double>?>(null) }
        Canvas(
            modifier.pointerInput(geometry, imageSize, pts) {
                var startShape: JSONObject? = null
                var cur = Triple(0.0, 0.0, 0.0)
                zoneGestures(
                    onTap = { p ->
                        val view = IntSize(size.width, size.height)
                        val at = screenToImage(p, view, imageSize)
                        val hit = pts.firstOrNull { m ->
                            val s = m.shapeJson()
                            val c = s.optJSONObject("center") ?: return@firstOrNull false
                            (map.image(c.num("x"), c.num("y")) - at).getDistance() < 36f / imageScale(view, imageSize)
                        }
                        if (hit != null) {
                            st.selected = hit.id
                        } else {
                            val (x, y) = map.photo(at)
                            addPoint(vm, ed, x, y, 0.08)
                        }
                    },
                    onStart = {
                        val m = pts.firstOrNull { it.id == st.selected } ?: return@zoneGestures
                        val s = m.shapeJson()
                        startShape = s
                        val c = s.optJSONObject("center")
                        cur = Triple(c?.num("x") ?: 0.5, c?.num("y") ?: 0.5, s.num("rx"))
                    },
                    onMove = { pan, zoom, _ ->
                        val id = st.selected ?: return@zoneGestures
                        val shape = startShape ?: return@zoneGestures
                        val view = IntSize(size.width, size.height)
                        val k = imageScale(view, imageSize)
                        val c = map.image(cur.first, cur.second) + pan / k
                        val (x, y) = map.photo(c)
                        val r = (cur.third * zoom).coerceIn(0.01, 0.6)
                        cur = Triple(x, y, r)
                        moving = cur
                        vm.liveEdit("cpmove$id", "Control Point") { execute("mask.update", JSONObject().put("id", id.toLong()).put("component", 0).put("shape", radial(shape, x, y, r, r)).toString()) }
                    },
                    onEnd = {
                        val id = st.selected
                        val (x, y, _) = cur
                        moving = null
                        vm.liveDone {
                            // the colours are sampled again where the point now is
                            if (id != null) vm.toolEdit(after = { vm.refreshMasks() }) { it.execute("mask.sampleColor", JSONObject().put("id", id.toLong()).put("component", 1).put("x", x).put("y", y).toString()) }
                        }
                    },
                )
            },
        ) {
            val view = IntSize(size.width.roundToInt(), size.height.roundToInt())
            val k = imageScale(view, imageSize)
            pts.forEach { m ->
                val s = m.shapeJson()
                val sel = m.id == st.selected
                val live = moving.takeIf { sel }
                val c0 = s.optJSONObject("center") ?: return@forEach
                val (x, y, r) = live ?: Triple(c0.num("x"), c0.num("y"), s.num("rx"))
                val c = imageToScreen(map.image(x, y), view, imageSize)
                if (sel) drawCircle(Color.White.copy(alpha = 0.6f), map.pixels(r) * k, c, style = Stroke(1.dp.toPx()))
                drawCircle(Color.Black.copy(alpha = 0.5f), 13.dp.toPx(), c)
                drawCircle(if (sel) Lc.highlight else Color.White, 11.dp.toPx(), c, style = Stroke(2.5.dp.toPx()))
            }
        }
    }

    override fun applied(vm: AppViewModel, ed: EditorState) = points(vm, ed).isNotEmpty()

    override fun delete(vm: AppViewModel, ed: EditorState) = vm.deleteOwnMasks(ed, KEY)
}

// ------------------------------------------------------------------ face

@Stable
class FaceState {
    var detecting by mutableStateOf(false)
}

/**
 * Face: the faces the phone finds (or the one tapped) get two masks: the face (an ellipse, the eyes
 * taken out of it) and the eyes. Skin smoothing softens the face's texture and fine contrast, face
 * light brightens or darkens it, eye clarity brightens the eyes and sharpens them. All faces at once.
 */
object FaceTool : CustomTool {
    private const val FACES = "faces"
    private const val EYES = "eyes"
    private fun state(ed: EditorState) = (ed.toolState as? FaceState) ?: FaceState().also { ed.toolState = it }

    override val hasOverlay = true

    override fun open(vm: AppViewModel, ed: EditorState) {
        ed.toolState = FaceState()
        vm.refreshMasks()
        if (vm.toolMaskIds(ed, FACES).isEmpty()) vm.launch { detect(vm, ed) }
    }

    private suspend fun detect(vm: AppViewModel, ed: EditorState) {
        val st = state(ed)
        val g = ed.geometry ?: vm.engineRead { viewGeometry(ed.photoId) } ?: return
        val img = ed.image ?: return
        st.detecting = true
        val faces = findFaces(vm)
        st.detecting = false
        if (faces.isEmpty()) {
            vm.tell(tr(R.string.no_face_tap))
            return
        }
        val map = ImageMap(g, img.width, img.height)
        faces.forEach { f ->
            val (a, b) = map.image(f.right.first, f.right.second) to map.image(f.left.first, f.left.second)
            addFace(vm, ed, map, (a + b) / 2f, (b - a).getDistance())
        }
    }

    /** Masks for a face whose eyes' middle is [mid] and eyes [d] apart (view image pixels). */
    private fun addFace(vm: AppViewModel, ed: EditorState, map: ImageMap, mid: Offset, d: Float) {
        val (fx, fy) = map.photo(mid + Offset(0f, d * 0.45f))
        val eyes = listOf(mid - Offset(d / 2, 0f), mid + Offset(d / 2, 0f)).map { map.photo(it) }
        val (frx, fry) = map.size(d * 1.1f) to map.size(d * 1.5f)
        val er = map.size(d * 0.3f)
        var face: UInt? = null
        var eye: UInt? = null
        vm.toolEdit(after = {
            face?.let { vm.setToolMaskIds(ed, FACES, vm.toolMaskIds(ed, FACES) + it) }
            eye?.let { vm.setToolMaskIds(ed, EYES, vm.toolMaskIds(ed, EYES) + it) }
            vm.refreshMasks()
        }) { s ->
            s.beginAdjustment("Face")
            try {
                s.execute("mask.add", JSONObject().put("kind", "radial").put("center", JSONArray().put(fx).put(fy)).put("rx", frx).put("ry", fry).put("feather", 70.0).put("name", tr(R.string.face_mask)).toString())
                val f = s.selectedMask() ?: return@toolEdit
                face = f
                eyes.forEach { (x, y) -> s.execute("mask.addComponent", JSONObject().put("id", f.toLong()).put("op", "subtract").put("kind", "radial").put("center", JSONArray().put(x).put(y)).put("rx", er).put("ry", er * 0.7).put("feather", 60.0).toString()) }
                s.execute("mask.adjust", JSONObject().put("id", f.toLong()).put("values", zeroAdjust()).toString())
                val (x0, y0) = eyes[0]
                s.execute("mask.add", JSONObject().put("kind", "radial").put("center", JSONArray().put(x0).put(y0)).put("rx", er).put("ry", er * 0.7).put("feather", 60.0).put("name", tr(R.string.eyes_mask)).toString())
                val e = s.selectedMask() ?: return@toolEdit
                eye = e
                val (x1, y1) = eyes[1]
                s.execute("mask.addComponent", JSONObject().put("id", e.toLong()).put("op", "add").put("kind", "radial").put("center", JSONArray().put(x1).put(y1)).put("rx", er).put("ry", er * 0.7).put("feather", 60.0).toString())
                s.execute("mask.adjust", JSONObject().put("id", e.toLong()).put("values", zeroAdjust()).toString())
            } finally {
                s.endAdjustment()
            }
        }
    }

    private fun faces(vm: AppViewModel, ed: EditorState) = vm.ownMasks(ed, FACES)

    private fun eyes(vm: AppViewModel, ed: EditorState) = vm.ownMasks(ed, EYES)

    override fun params(vm: AppViewModel, ed: EditorState): List<PanelParam> {
        val face = faces(vm, ed).firstOrNull()?.adjustJson() ?: JSONObject()
        val eye = eyes(vm, ed).firstOrNull()?.adjustJson() ?: JSONObject()
        val smooth = -face.num("texture")
        val light = face.num("exposure") * 100
        val bright = eye.num("clarity") * 2
        fun setFaces(values: (Double) -> Map<String, Double>, v: Double) = faces(vm, ed).forEach { m -> vm.adjustLive("face${m.id}", m.id, values(v)) }
        fun setEyes(values: (Double) -> Map<String, Double>, v: Double) = eyes(vm, ed).forEach { m -> vm.adjustLive("eyes${m.id}", m.id, values(v)) }
        val smoothing = { s: Double -> mapOf("texture" to -s, "clarity" to -0.35 * s, "sharpness" to -0.2 * s) }
        val lighting = { l: Double -> mapOf("exposure" to l / 100) }
        val clarity = { b: Double -> mapOf("exposure" to b / 250, "clarity" to b / 2, "saturation" to b / 6) }
        val done = { vm.liveDone { vm.refreshMasks() } }
        return listOf(
            PanelParam("fc.smooth", tr(R.string.skin_smoothing), virtualControl("fc.smooth", tr(R.string.skin_smoothing), smooth, 0.0, 100.0, track = ai.storyteller.lightcraft.core.SliderTrack.Plain), { setFaces(smoothing, it) }, done, { setFaces(smoothing, 0.0); done() }),
            PanelParam("fc.light", tr(R.string.face_light), virtualControl("fc.light", tr(R.string.face_light), light, -100.0, 100.0), { setFaces(lighting, it) }, done, { setFaces(lighting, 0.0); done() }),
            PanelParam("fc.eyes", tr(R.string.eye_clarity), virtualControl("fc.eyes", tr(R.string.eye_clarity), bright, 0.0, 100.0, track = ai.storyteller.lightcraft.core.SliderTrack.Plain), { setEyes(clarity, it) }, done, { setEyes(clarity, 0.0); done() }),
        )
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        val st = state(ed)
        Hint(if (st.detecting) tr(R.string.detecting_faces) else if (faces(vm, ed).isEmpty()) tr(R.string.no_face_tap) else tr(R.string.face_hint))
        ChipRow { item { ToolChip(tr(R.string.detect_faces), enabled = !st.detecting) { vm.launch { detect(vm, ed) } } } }
    }

    @Composable
    override fun Overlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
        val map = ImageMap(geometry, imageSize.width, imageSize.height)
        val shown = faces(vm, ed)
        Canvas(
            modifier.pointerInput(geometry, imageSize) {
                zoneGestures(
                    onTap = { p ->
                        val view = IntSize(size.width, size.height)
                        // a tap: a face there (its eyes about a sixth of the picture's width apart)
                        val at = screenToImage(p, view, imageSize)
                        addFace(vm, ed, map, at, imageSize.width / 7f)
                    },
                    onStart = {},
                    onMove = { _, _, _ -> },
                    onEnd = {},
                )
            },
        ) {
            val view = IntSize(size.width.roundToInt(), size.height.roundToInt())
            val k = imageScale(view, imageSize)
            shown.forEach { m ->
                val s = m.shapeJson()
                val c0 = s.optJSONObject("center") ?: return@forEach
                val c = imageToScreen(map.image(c0.num("x"), c0.num("y")), view, imageSize)
                val (rx, ry) = map.pixels(s.num("rx")) * k to map.pixels(s.num("ry")) * k
                drawOval(Color.White.copy(alpha = 0.7f), Offset(c.x - rx, c.y - ry), Size(rx * 2, ry * 2), style = Stroke(1.5.dp.toPx()))
            }
        }
    }

    override fun applied(vm: AppViewModel, ed: EditorState) = faces(vm, ed).isNotEmpty()

    override fun delete(vm: AppViewModel, ed: EditorState) {
        vm.deleteOwnMasks(ed, FACES)
        vm.deleteOwnMasks(ed, EYES)
    }
}

// ------------------------------------------------------------------ vignette

/**
 * Vignette: brightness outside and inside a zone whose centre is dragged and whose size is pinched
 * (an ellipse of the picture's shape), with its softness. Two masks of the engine's: the outside
 * (the zone inverted) and the inside.
 */
object VignetteTool : CustomTool {
    private const val KEY = "vignette"

    override val hasOverlay = true

    override fun open(vm: AppViewModel, ed: EditorState) {
        ed.toolState = null
        vm.refreshMasks()
        if (vm.toolMaskIds(ed, KEY).size < 2) vm.launch { create(vm, ed) }
    }

    private suspend fun create(vm: AppViewModel, ed: EditorState) {
        val g = ed.geometry ?: vm.engineRead { viewGeometry(ed.photoId) } ?: return
        val img = ed.image ?: return
        val map = ImageMap(g, img.width, img.height)
        val (x, y) = map.photo(Offset(img.width / 2f, img.height / 2f))
        val rx = map.size(img.width * 0.42f)
        val ry = map.size(img.height * 0.42f)
        val made = mutableListOf<UInt>()
        vm.toolEdit(after = {
            vm.setToolMaskIds(ed, KEY, made.toList())
            vm.refreshMasks()
        }) { s ->
            s.beginAdjustment("Vignette")
            try {
                for ((name, invert) in listOf(tr(R.string.vignette_outer) to true, tr(R.string.vignette_inner) to false)) {
                    s.execute("mask.add", JSONObject().put("kind", "radial").put("center", JSONArray().put(x).put(y)).put("rx", rx).put("ry", ry).put("feather", 80.0).put("invert", invert).put("name", name).toString())
                    val id = s.selectedMask() ?: return@toolEdit
                    made += id
                    s.execute("mask.adjust", JSONObject().put("id", id.toLong()).put("values", zeroAdjust()).toString())
                }
            } finally {
                s.endAdjustment()
            }
        }
    }

    private fun masks(vm: AppViewModel, ed: EditorState) = vm.ownMasks(ed, KEY)

    override fun params(vm: AppViewModel, ed: EditorState): List<PanelParam> {
        val ms = masks(vm, ed)
        val outer = ms.getOrNull(0)
        val inner = ms.getOrNull(1)
        val shape = outer?.shapeJson() ?: JSONObject()
        val done = { vm.liveDone { vm.refreshMasks() } }
        fun feather(v: Double) = ms.forEach { m -> vm.liveEdit("vgf${m.id}", "Vignette") { execute("mask.update", JSONObject().put("id", m.id.toLong()).put("component", 0).put("shape", JSONObject(m.shape).put("feather", v)).toString()) } }
        return listOf(
            PanelParam("vg.outer", tr(R.string.vignette_outer), virtualControl("vg.outer", tr(R.string.vignette_outer), (outer?.adjustJson()?.num("exposure") ?: 0.0) * 50, -100.0, 100.0), { v -> outer?.let { vm.adjustLive("vgo", it.id, mapOf("exposure" to v / 50)) } }, done, { outer?.let { vm.adjustLive("vgo", it.id, mapOf("exposure" to 0.0)) }; done() }),
            PanelParam("vg.inner", tr(R.string.vignette_inner), virtualControl("vg.inner", tr(R.string.vignette_inner), (inner?.adjustJson()?.num("exposure") ?: 0.0) * 50, -100.0, 100.0), { v -> inner?.let { vm.adjustLive("vgi", it.id, mapOf("exposure" to v / 50)) } }, done, { inner?.let { vm.adjustLive("vgi", it.id, mapOf("exposure" to 0.0)) }; done() }),
            PanelParam("vg.feather", tr(R.string.feather_label), virtualControl("vg.feather", tr(R.string.feather_label), shape.optDouble("feather", 80.0), 0.0, 100.0, 80.0, track = ai.storyteller.lightcraft.core.SliderTrack.Plain), { feather(it) }, done, { feather(80.0); done() }),
        )
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) = Hint(tr(R.string.vignette_hint))

    @Composable
    override fun Overlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
        val map = ImageMap(geometry, imageSize.width, imageSize.height)
        val ms = masks(vm, ed)
        var live by androidx.compose.runtime.remember { mutableStateOf<DoubleArray?>(null) }
        Canvas(
            modifier.pointerInput(geometry, imageSize, ms) {
                var cur = DoubleArray(4)
                zoneGestures(
                    onTap = {},
                    onStart = {
                        val s = ms.firstOrNull()?.shapeJson() ?: return@zoneGestures
                        val c = s.optJSONObject("center")
                        cur = doubleArrayOf(c?.num("x") ?: 0.5, c?.num("y") ?: 0.5, s.num("rx"), s.num("ry"))
                    },
                    onMove = { pan, zoom, _ ->
                        if (ms.isEmpty()) return@zoneGestures
                        val view = IntSize(size.width, size.height)
                        val k = imageScale(view, imageSize)
                        val (x, y) = map.photo(map.image(cur[0], cur[1]) + pan / k)
                        cur = doubleArrayOf(x, y, (cur[2] * zoom).coerceIn(0.02, 1.5), (cur[3] * zoom).coerceIn(0.02, 1.5))
                        live = cur.copyOf()
                        ms.forEach { m -> vm.liveEdit("vgm${m.id}", "Vignette") { execute("mask.update", JSONObject().put("id", m.id.toLong()).put("component", 0).put("shape", radial(m.shapeJson(), cur[0], cur[1], cur[2], cur[3])).toString()) } }
                    },
                    onEnd = {
                        live = null
                        vm.liveDone { vm.refreshMasks() }
                    },
                )
            },
        ) {
            val s = ms.firstOrNull()?.shapeJson() ?: return@Canvas
            val view = IntSize(size.width.roundToInt(), size.height.roundToInt())
            val k = imageScale(view, imageSize)
            val c0 = s.optJSONObject("center") ?: return@Canvas
            val v = live ?: doubleArrayOf(c0.num("x"), c0.num("y"), s.num("rx"), s.num("ry"))
            val c = imageToScreen(map.image(v[0], v[1]), view, imageSize)
            val (rx, ry) = map.pixels(v[2]) * k to map.pixels(v[3]) * k
            drawOval(Color.White.copy(alpha = 0.6f), Offset(c.x - rx, c.y - ry), Size(rx * 2, ry * 2), style = Stroke(1.dp.toPx()))
            drawCircle(Color.Black.copy(alpha = 0.5f), 13.dp.toPx(), c)
            drawCircle(Color.White, 11.dp.toPx(), c, style = Stroke(2.5.dp.toPx()))
        }
    }

    override fun applied(vm: AppViewModel, ed: EditorState) = masks(vm, ed).any { m -> m.adjustJson().let { a -> a.keys().asSequence().any { abs(a.num(it)) > 1e-6 } } }

    override fun delete(vm: AppViewModel, ed: EditorState) = vm.deleteOwnMasks(ed, KEY)
}

// ------------------------------------------------------------------ lens blur

/**
 * Lens blur's zone on the photo: drag it, pinch it to size, turn it with two fingers; its outline
 * shows (an ellipse, or the band's two lines). The blur itself is the engine's (`lens_blur`).
 */
object LensBlurTool : CustomTool {
    override val hasOverlay = true

    override fun open(vm: AppViewModel, ed: EditorState) {
        // a first blur, so the tool shows what it does
        if ((ed.control("lensBlur.amount")?.value ?: 0.0) <= 0.0) {
            vm.toolEdit { it.setControl("lensBlur.amount", 40.0) }
        }
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        val band = (ed.control("lensBlur.shape")?.value ?: 0.0) >= 0.5
        Hint(tr(R.string.lens_blur_hint))
        ChipRow {
            item { ToolChip(tr(R.string.shape_ellipse), on = !band) { vm.toolEdit { it.setControl("lensBlur.shape", 0.0) } } }
            item { ToolChip(tr(R.string.shape_linear), on = band) { vm.toolEdit { it.setControl("lensBlur.shape", 1.0) } } }
        }
    }

    @Composable
    override fun Overlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
        val value = { id: String -> ed.control(id)?.value ?: 0.0 }
        Canvas(
            modifier.pointerInput(imageSize) {
                var x = 0.0
                var y = 0.0
                var sz = 0.0
                var angle = 0.0
                zoneGestures(
                    onTap = {},
                    onStart = {
                        x = value("lensBlur.x"); y = value("lensBlur.y"); sz = value("lensBlur.size"); angle = value("lensBlur.angle")
                    },
                    onMove = { pan, zoom, rotation ->
                        val r = fittedRect(IntSize(size.width, size.height), imageSize)
                        x = (x + pan.x / r.width * 100).coerceIn(-50.0, 50.0)
                        y = (y + pan.y / r.height * 100).coerceIn(-50.0, 50.0)
                        if (zoom != 1f) sz = (sz + 50 * ln(zoom.toDouble()) / ln(2.0)).coerceIn(-100.0, 100.0)
                        angle = ((angle + rotation + 90) % 180 + 180) % 180 - 90
                        val values = JSONObject().put("lensBlur.x", x).put("lensBlur.y", y).put("lensBlur.size", sz).put("lensBlur.angle", angle)
                        vm.liveEdit("lensblur", "Lens Blur") { execute("develop.set", JSONObject().put("values", values).toString()) }
                    },
                    onEnd = { vm.liveDone() },
                )
            },
        ) {
            val r = fittedRect(IntSize(size.width.roundToInt(), size.height.roundToInt()), imageSize)
            if (r.width <= 0f) return@Canvas
            val c = Offset(r.left + (0.5f + value("lensBlur.x").toFloat() / 100) * r.width, r.top + (0.5f + value("lensBlur.y").toFloat() / 100) * r.height)
            val radius = 0.25f * minOf(r.width, r.height) * Math.pow(2.0, value("lensBlur.size") / 50).toFloat()
            val stroke = Stroke(1.5.dp.toPx())
            rotate(value("lensBlur.angle").toFloat(), c) {
                if (value("lensBlur.shape") >= 0.5) {
                    val far = hypot(size.width, size.height)
                    drawLine(Color.White.copy(alpha = 0.8f), Offset(c.x - far, c.y - radius / 2), Offset(c.x + far, c.y - radius / 2), stroke.width)
                    drawLine(Color.White.copy(alpha = 0.8f), Offset(c.x - far, c.y + radius / 2), Offset(c.x + far, c.y + radius / 2), stroke.width)
                } else {
                    drawOval(Color.White.copy(alpha = 0.8f), Offset(c.x - radius * 1.3f, c.y - radius), Size(radius * 2.6f, radius * 2), style = stroke)
                }
            }
            drawCircle(Color.Black.copy(alpha = 0.5f), 13.dp.toPx(), c)
            drawCircle(Color.White, 11.dp.toPx(), c, style = Stroke(2.5.dp.toPx()))
        }
    }
}

