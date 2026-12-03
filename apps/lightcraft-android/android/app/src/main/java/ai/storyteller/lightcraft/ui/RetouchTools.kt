package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.R
import ai.storyteller.lightcraft.core.DevelopControl
import ai.storyteller.lightcraft.core.SliderTrack
import ai.storyteller.lightcraft.core.ViewGeometry
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.PointF
import android.media.FaceDetector
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/**
 * The Retouch category's tools, the row over the main tools while Retouch is open. Each works on
 * the photo itself (its overlay takes the finger) and keeps its work in the edit, non-destructive:
 * Red eye as the engine's red eye corrections, Brush as one mask per effect (its role names it), Selective as a mask per control point,
 * Face as a skin mask and an eyes mask made from the faces found.
 */
enum class RetouchTool(@StringRes private val labelRes: Int, val icon: Glyph) {
    RED_EYE(R.string.rt_red_eye, MdIcon.RedEye),
    BRUSH(R.string.rt_brush, MdIcon.Brush),
    SELECTIVE(R.string.rt_selective, MdIcon.Adjust),
    FACE(R.string.rt_face, MdIcon.Face);

    /** Its name in the app's language, read when shown. */
    val label: String get() = tr(labelRes)
}

/**
 * An effect Brush paints: the engine's local adjustment [key], kept in the mask of role
 * `brush.<key>`; the Strength slider (−100..100) times [scale] is the adjustment's value.
 */
enum class BrushEffect(val key: String, @StringRes private val labelRes: Int, val scale: Double) {
    EXPOSURE("exposure", R.string.rt_exposure, 0.02),
    TEMPERATURE("temp", R.string.rt_temperature, 1.0),
    SATURATION("saturation", R.string.rt_saturation, 1.0),
    STRUCTURE("clarity", R.string.rt_structure, 1.0);

    val role: String get() = "brush.$key"
    val label: String get() = tr(labelRes)
}

/** A slider of a Selective point: the local adjustment [key], the slider (−100..100) times [scale]. */
enum class PointControl(val key: String, @StringRes private val labelRes: Int, val scale: Double) {
    BRIGHTNESS("exposure", R.string.rt_brightness, 0.02),
    CONTRAST("contrast", R.string.rt_contrast, 1.0),
    SATURATION("saturation", R.string.rt_saturation, 1.0),
    STRUCTURE("clarity", R.string.rt_structure, 1.0);

    val label: String get() = tr(labelRes)
}

/** Face's amounts (0..100), as the engine reads them back from the faces' masks. */
class FaceAmounts(val smooth: Double, val light: Double, val eyes: Double)

/** A red eye correction as the engine has it: the zone's centre (the photo's 0–1) and radii (fractions of the long edge). */
class RedEyeMark(val x: Double, val y: Double, val rx: Double, val ry: Double, val darken: Double, val pet: Boolean)

/** A mask a Retouch tool keeps ([role]: `brush.exposure`, `selective`, `face.skin`…), as `retouch.state` lists it. */
class RetouchMask(val id: UInt, val role: String, val name: String, val adjust: JSONObject, val x: Double?, val y: Double?, val radius: Double?) {
    fun value(key: String): Double = adjust.optDouble(key, 0.0)
}

/** What the Retouch tools show and edit, for the photo being edited. */
@Stable
class RetouchState {
    /** The open tool of the category (none: just its row). */
    var tool by mutableStateOf<RetouchTool?>(null)

    /** Red eye: the corrections, the one picked, and the zone, intensity and kind new ones get. */
    var redEyes by mutableStateOf<List<RedEyeMark>>(emptyList())
    var selectedEye by mutableStateOf<Int?>(null)
    var eyeZone by mutableFloatStateOf(0.03f)
    var eyeDarken by mutableFloatStateOf(60f)
    var pet by mutableStateOf(false)

    /** Brush: the effect painted, the strength a new effect's mask gets, the brush, the eraser, the painted area shown. */
    var brushEffect by mutableStateOf(BrushEffect.EXPOSURE)
    var brushStrength by mutableStateOf<Map<BrushEffect, Double>>(emptyMap())
    var brushSize by mutableFloatStateOf(0.06f)
    var brushHardness by mutableFloatStateOf(50f)
    var eraser by mutableStateOf(false)
    var showArea by mutableStateOf(false)

    /** Selective: the picked control point (its mask's id). */
    var selectedPoint by mutableStateOf<UInt?>(null)

    /** The control points, as masks with their place and radius. */
    val points: List<RetouchMask> get() = masks.filter { it.role == "selective" && it.x != null && it.y != null }

    /** A pinch on the photo is the picked point's (its radius), not the photo's zoom. */
    val pinchesPoint: Boolean get() = tool == RetouchTool.SELECTIVE && selectedPoint != null

    /** Face: the amounts of the faces' retouch (none: no face retouched), and how many faces the last detection found. */
    var face by mutableStateOf<FaceAmounts?>(null)
    var facesFound by mutableStateOf<Int?>(null)

    /** The masks the tools keep. */
    var masks by mutableStateOf<List<RetouchMask>>(emptyList())

    /** Values while a finger moves a slider (before the engine has them back), by slider id. */
    var live by mutableStateOf<Map<String, Double>>(emptyMap())

    /** A detection is running. */
    var busy by mutableStateOf(false)

    fun mask(role: String): RetouchMask? = masks.firstOrNull { it.role == role }

    /** Read `retouch.state`'s answer. */
    fun read(state: JSONObject) {
        val eyes = state.optJSONArray("redEyes")
        redEyes = (0 until (eyes?.length() ?: 0)).mapNotNull { i ->
            val e = eyes?.optJSONObject(i) ?: return@mapNotNull null
            val c = e.optJSONArray("center") ?: return@mapNotNull null
            RedEyeMark(c.optDouble(0), c.optDouble(1), e.optDouble("rx", 0.02), e.optDouble("ry", 0.02), e.optDouble("darken", 50.0), e.optBoolean("pet"))
        }
        selectedEye = selectedEye?.takeIf { it < redEyes.size }
        val ms = state.optJSONArray("masks")
        masks = (0 until (ms?.length() ?: 0)).mapNotNull { i ->
            val m = ms?.optJSONObject(i) ?: return@mapNotNull null
            val c = m.optJSONArray("center")
            RetouchMask(
                m.optLong("id").toUInt(),
                m.optString("role"),
                m.optString("name"),
                m.optJSONObject("adjust") ?: JSONObject(),
                c?.optDouble(0),
                c?.optDouble(1),
                if (m.has("radius")) m.optDouble("radius") else null,
            )
        }
        selectedPoint = selectedPoint?.takeIf { id -> masks.any { it.id == id } }
        face = state.optJSONObject("face")?.let { FaceAmounts(it.optDouble("smooth", 0.0), it.optDouble("light", 0.0), it.optDouble("eyes", 0.0)) }
    }
}

// ------------------------------------------------------------------ faces (Android's own detector, on the phone)

/** A face the phone found on a picture: its eyes and their distance, in the picture's pixels. */
class FoundFace(val left: Offset, val right: Offset, val eyesDistance: Float)

/**
 * The picture [image] at most [edge] pixels across, in the 16-bit form Android's face detector
 * reads (an even width). Done where the picture is safe to read (the main thread: the view's drafts
 * are drawn into from elsewhere), so the detection can run off it.
 */
fun faceInput(image: ImageBitmap, edge: Int = 1024): Pair<Bitmap, Float> {
    val src = image.asAndroidBitmap()
    val scale = min(1f, edge.toFloat() / max(src.width, src.height).coerceAtLeast(1))
    var w = (src.width * scale).toInt().coerceAtLeast(2)
    if (w % 2 == 1) w -= 1
    val h = (src.height * scale).toInt().coerceAtLeast(1)
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
    android.graphics.Canvas(out).drawBitmap(src, null, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
    return out to w.toFloat() / src.width
}

/**
 * The faces on [input] (from [faceInput], its [scale]), with Android's built-in detector
 * (`android.media.FaceDetector`: offline, no Play Services), as pixels of the original picture. It
 * finds upright faces and gives their eyes' middle and distance.
 */
fun findFaces(input: Bitmap, scale: Float, most: Int = 8): List<FoundFace> {
    val faces = arrayOfNulls<FaceDetector.Face>(most)
    val n = runCatching { FaceDetector(input.width, input.height, most).findFaces(input, faces) }.getOrDefault(0)
    input.recycle()
    val mid = PointF()
    return (0 until n).mapNotNull { faces[it] }.filter { it.confidence() >= 0.3f }.map { f ->
        f.getMidPoint(mid)
        val d = f.eyesDistance()
        FoundFace(Offset((mid.x - d / 2) / scale, mid.y / scale), Offset((mid.x + d / 2) / scale, mid.y / scale), d / scale)
    }
}

// ------------------------------------------------------------------ the row, the panels and the overlays

/** The category's tools, centred in cells of one width (scrolling on a phone too narrow for them). */
@Composable
fun RetouchRow(vm: AppViewModel, ed: EditorState) {
    EqualCellsRow(RetouchTool.entries, minCell = 60.dp, maxCell = 84.dp, modifier = Modifier.height(68.1.dp)) { t, cell ->
        ToolButton(t.icon, t.label, showLabel = true, selected = ed.retouch.tool == t, modifier = cell) { vm.selectRetouchTool(t) }
    }
}

/** A slider of a Retouch tool (not an engine control: its value is the tool's). */
fun retouchControl(id: String, label: String, min: Double, max: Double, default: Double, value: Double, centered: Boolean = false, decimals: Int = 0) =
    DevelopControl(id, label, "", "", min, max, default, 1.0, decimals.toUByte(), value, if (centered) SliderTrack.Centered else SliderTrack.Plain)

/** A slider of a Retouch tool: [value] shown live while moved ([RetouchState.live]), [onSet] as it moves, [onDone] at the end. */
@Composable
fun RetouchSlider(
    ed: EditorState,
    id: String,
    label: String,
    min: Double,
    max: Double,
    default: Double,
    value: Double,
    centered: Boolean = false,
    onSet: (Double) -> Unit,
    onDone: () -> Unit,
) {
    val shown = ed.retouch.live[id] ?: value
    DevelopSlider(
        retouchControl(id, label, min, max, default, shown, centered),
        onChange = {
            ed.retouch.live = ed.retouch.live + (id to it)
            onSet(it)
        },
        onFinished = onDone,
        onReset = {
            ed.retouch.live = ed.retouch.live + (id to default)
            onSet(default)
            onDone()
        },
        label = label,
    )
}

/** A line of help in a panel (what a tap on the photo does, what was found). */
@Composable
fun RetouchHint(text: String) {
    FitText(
        text,
        color = Lc.panelTextSoft,
        fontSize = 14.sp,
        minFontSize = 11.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/** The open Retouch tool's panel. */
@Composable
fun RetouchSheet(vm: AppViewModel, ed: EditorState, modifier: Modifier) {
    when (ed.retouch.tool) {
        RetouchTool.RED_EYE -> RedEyeSheet(vm, ed, modifier)
        RetouchTool.BRUSH -> BrushSheet(vm, ed, modifier)
        RetouchTool.SELECTIVE -> SelectiveSheet(vm, ed, modifier)
        RetouchTool.FACE -> FaceSheet(vm, ed, modifier)
        null -> {}
    }
}

/** The open Retouch tool's overlay on the photo (its touches come back as the photo's points). */
@Composable
fun RetouchOverlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
    when (ed.retouch.tool) {
        RetouchTool.RED_EYE -> RedEyeOverlay(vm, ed, geometry, imageSize, modifier)
        RetouchTool.BRUSH -> BrushOverlay(vm, ed, geometry, imageSize, modifier)
        RetouchTool.SELECTIVE -> SelectiveOverlay(vm, ed, geometry, imageSize, modifier)
        // Face works from its panel: nothing to touch on the photo
        RetouchTool.FACE, null -> {}
    }
}

/** A finger on an overlay: a tap (lifted still), a drag (moved past the slop), or two fingers (the photo's). */
private enum class Touch { TAP, DRAG, PHOTO, HELD }

// ------------------------------------------------------------------ Red eye

/**
 * Red eye's panel: Detect (the phone finds the faces' eyes and corrects them) and Animal eyes (a
 * flash's glow in a pet's eyes, green or yellow, rather than red); the zone and intensity, of the
 * picked eye (else of the next ones); Delete for the picked eye.
 */
@Composable
fun RedEyeSheet(vm: AppViewModel, ed: EditorState, modifier: Modifier) {
    val r = ed.retouch
    val eye = r.selectedEye?.let { r.redEyes.getOrNull(it) }
    Column(modifier) {
        LazyColumn(Modifier.sheetList(), contentPadding = PaddingValues(top = 8.dp, bottom = 12.dp)) {
            item(key = "buttons") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PanelButton(tr(R.string.rt_detect), LcIcon.Auto, enabled = !r.busy, modifier = Modifier.weight(1f, fill = false)) { vm.detectRedEyes() }
                    PanelButton(tr(R.string.rt_pet_eye), active = eye?.pet ?: r.pet, modifier = Modifier.weight(1f, fill = false)) { vm.setRedEyePet(!(eye?.pet ?: r.pet)) }
                    if (eye != null) PanelIconButton(LcIcon.Trash, tr(R.string.rt_delete_eye)) { vm.deleteRedEye() }
                }
            }
            item(key = "hint") {
                RetouchHint(if (r.redEyes.isEmpty()) tr(R.string.rt_red_eye_hint) else tr(R.string.rt_eyes_corrected, r.redEyes.size))
            }
            item(key = "zone") {
                // thousandths of the long edge
                val zone = (eye?.rx ?: r.eyeZone.toDouble()) * 1000
                RetouchSlider(ed, "redEye.zone", tr(R.string.rt_zone), 5.0, 80.0, 30.0, zone, onSet = { vm.setRedEyeZone(it / 1000) }, onDone = { vm.retouchSliderDone() })
            }
            item(key = "intensity") {
                val darken = eye?.darken ?: r.eyeDarken.toDouble()
                RetouchSlider(ed, "redEye.intensity", tr(R.string.rt_intensity), 0.0, 100.0, 60.0, darken, onSet = { vm.setRedEyeDarken(it) }, onDone = { vm.retouchSliderDone() })
            }
        }
    }
}

/**
 * The red eye corrections over the photo, a ring round each zone (the picked one bright): tap an
 * eye to correct it there (or to pick a correction), drag the picked one to move it.
 */
@Composable
fun RedEyeOverlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
    val r = ed.retouch
    val eyes = r.redEyes
    val picked by rememberUpdatedState(r.selectedEye)
    var dragBy by remember { mutableStateOf(Offset.Zero) }
    Canvas(
        modifier.pointerInput(geometry, imageSize, eyes) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val map = ViewMap(geometry, fittedRect(size, imageSize))
                val hit = eyes.indexOfFirst { (map.screen(it.x, it.y) - down.position).getDistance() <= max(map.radius(max(it.rx, it.ry)), 24f) }
                var last = down.position
                val touch = touchKind(down.position) { last = it }
                when (touch) {
                    Touch.TAP -> if (hit >= 0) vm.selectRedEye(hit) else map.photo(down.position).let { (x, y) -> vm.addRedEye(x, y) }
                    Touch.DRAG -> if (hit >= 0 && hit == picked) {
                        dragBy = last - down.position
                        followFinger(down.position) {
                            last = it
                            dragBy = it - down.position
                        }
                        val e = eyes[hit]
                        val at = map.screen(e.x, e.y) + (last - down.position)
                        dragBy = Offset.Zero
                        map.photo(at).let { (x, y) -> vm.moveRedEye(x, y) }
                    }
                    else -> {}
                }
            }
        },
    ) {
        val map = ViewMap(geometry, fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize))
        eyes.forEachIndexed { i, e ->
            val selected = i == r.selectedEye
            val at = map.screen(e.x, e.y) + if (selected) dragBy else Offset.Zero
            val radius = map.radius(max(e.rx, e.ry))
            drawCircle(Color.Black.copy(alpha = 0.35f), radius, at, style = Stroke(3.dp.toPx()))
            drawCircle(if (selected) Color.White else Color.White.copy(alpha = 0.6f), radius, at, style = Stroke(if (selected) 2.dp.toPx() else 1.5.dp.toPx()))
        }
    }
}

// ------------------------------------------------------------------ Brush

/**
 * Brush's panel: the effect to paint (two rows of two), Eraser, Show area (the painted area tinted
 * over the photo) and Clear; the effect's strength (its whole painted area at once), the brush's
 * size and hardness.
 */
@Composable
fun BrushSheet(vm: AppViewModel, ed: EditorState, modifier: Modifier) {
    val r = ed.retouch
    val effect = r.brushEffect
    val mask = r.mask(effect.role)
    Column(modifier) {
        LazyColumn(Modifier.sheetList(), contentPadding = PaddingValues(top = 8.dp, bottom = 12.dp)) {
            item(key = "effects") {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    BrushEffect.entries.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            pair.forEach { e ->
                                PanelButton(e.label, active = e == effect, modifier = Modifier.weight(1f)) { vm.setBrushEffect(e) }
                            }
                        }
                    }
                }
            }
            item(key = "tools") {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp).heightIn(min = 40.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PanelButton(tr(R.string.rt_eraser), active = r.eraser, modifier = Modifier.weight(1f, fill = false)) { vm.setBrushEraser(!r.eraser) }
                    PanelButton(tr(R.string.rt_show_area), active = r.showArea, modifier = Modifier.weight(1f, fill = false)) { vm.setBrushShowArea(!r.showArea) }
                    if (mask != null) PanelIconButton(LcIcon.Trash, tr(R.string.rt_clear_effect)) { vm.clearBrushEffect() }
                }
            }
            item(key = "hint") { RetouchHint(tr(if (r.eraser) R.string.rt_erase_hint else R.string.rt_brush_hint)) }
            item(key = "strength") {
                val strength = mask?.let { it.value(effect.key) / effect.scale } ?: r.brushStrength[effect] ?: 30.0
                RetouchSlider(ed, "brush.strength.${effect.key}", tr(R.string.rt_strength), -100.0, 100.0, 30.0, strength, centered = true, onSet = { vm.setBrushStrength(it) }, onDone = { vm.retouchSliderDone() })
            }
            item(key = "size") {
                RetouchSlider(ed, "brush.size", tr(R.string.rt_size), 1.0, 30.0, 6.0, r.brushSize * 100.0, onSet = { r.brushSize = (it / 100).toFloat() }, onDone = { r.live = r.live - "brush.size" })
            }
            item(key = "hardness") {
                RetouchSlider(ed, "brush.hardness", tr(R.string.rt_hardness), 0.0, 100.0, 50.0, r.brushHardness.toDouble(), onSet = { r.brushHardness = it.toFloat() }, onDone = { r.live = r.live - "brush.hardness" })
            }
        }
    }
}

/**
 * The finger's brush on the photo: one finger paints the open effect (or erases it) along its path,
 * a tap leaves a dab; the brush's circle follows the finger. Two fingers move the photo.
 */
@Composable
fun BrushOverlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
    val r = ed.retouch
    var stroke by remember { mutableStateOf<List<Offset>>(emptyList()) }
    Canvas(
        modifier.pointerInput(geometry, imageSize) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val map = ViewMap(geometry, fittedRect(size, imageSize))
                val path = mutableListOf(down.position)
                stroke = path.toList()
                val touch = touchKind(down.position) { path.add(it); stroke = path.toList() }
                when (touch) {
                    Touch.TAP -> vm.retouchBrushStroke(listOf(map.photo(down.position)))
                    Touch.DRAG, Touch.HELD -> {
                        followFinger(down.position) {
                            if ((it - path.last()).getDistance() >= 2f) {
                                path.add(it)
                                stroke = path.toList()
                            }
                        }
                        vm.retouchBrushStroke(path.map { map.photo(it) })
                    }
                    Touch.PHOTO -> {}
                }
                stroke = emptyList()
            }
        },
    ) {
        if (stroke.isEmpty()) return@Canvas
        val map = ViewMap(geometry, fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize))
        val radius = map.radius(r.brushSize.toDouble())
        val tint = if (r.eraser) Color(0xFFFF5252) else Color.White
        if (stroke.size > 1) {
            val line = androidx.compose.ui.graphics.Path().apply {
                moveTo(stroke[0].x, stroke[0].y)
                stroke.drop(1).forEach { lineTo(it.x, it.y) }
            }
            drawPath(line, tint.copy(alpha = 0.3f), style = Stroke(radius * 2, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
        val at = stroke.last()
        drawCircle(Color.Black.copy(alpha = 0.35f), radius, at, style = Stroke(3.dp.toPx()))
        drawCircle(tint, radius, at, style = Stroke(1.5.dp.toPx()))
        // the hard core: where the brush paints at full strength
        drawCircle(tint.copy(alpha = 0.6f), radius * (0.2f + 0.8f * r.brushHardness / 100f), at, style = Stroke(1.dp.toPx()))
    }
}

// ------------------------------------------------------------------ Selective

/**
 * Selective's panel: with no point picked, how to add one; with one, Delete, its size and its
 * brightness, contrast, saturation and structure (for the colours like the point's, round it).
 */
@Composable
fun SelectiveSheet(vm: AppViewModel, ed: EditorState, modifier: Modifier) {
    val r = ed.retouch
    val point = r.selectedPoint?.let { id -> r.points.firstOrNull { it.id == id } }
    Column(modifier) {
        LazyColumn(Modifier.sheetList(), contentPadding = PaddingValues(top = 8.dp, bottom = 12.dp)) {
            if (point == null) {
                item(key = "hint") { RetouchHint(tr(R.string.rt_selective_hint)) }
                return@LazyColumn
            }
            item(key = "head") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 40.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FitText(point.name, color = Lc.text, fontSize = 15.sp, minFontSize = 11.sp, modifier = Modifier.weight(1f))
                    PanelIconButton(LcIcon.Trash, tr(R.string.rt_delete_point)) { vm.deleteSelective() }
                }
            }
            item(key = "hint") { RetouchHint(tr(R.string.rt_point_hint)) }
            PointControl.entries.forEach { c ->
                item(key = c.key) {
                    RetouchSlider(
                        ed, "point.${point.id}.${c.key}", c.label, -100.0, 100.0, 0.0, point.value(c.key) / c.scale, centered = true,
                        onSet = { vm.setSelectiveValue(c, it) }, onDone = { vm.retouchSliderDone() },
                    )
                }
            }
            item(key = "size") {
                RetouchSlider(
                    ed, "point.${point.id}.size", tr(R.string.rt_size), 1.0, 60.0, 12.0, (point.radius ?: 0.12) * 100,
                    onSet = {}, onDone = { vm.setSelectiveRadius((ed.retouch.live["point.${point.id}.size"] ?: 12.0) / 100) },
                )
            }
        }
    }
}

/**
 * The control points over the photo (the picked one with its circle): tap the photo to add one
 * there, tap a point to pick it, drag a point to move it (its colours are those of its new place),
 * pinch with a point picked to change its radius.
 */
@Composable
fun SelectiveOverlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
    val r = ed.retouch
    val points = r.points
    val picked by rememberUpdatedState(r.selectedPoint)
    var dragBy by remember { mutableStateOf(Offset.Zero) }
    var pinchBy by remember { mutableFloatStateOf(1f) }
    Canvas(
        modifier.pointerInput(geometry, imageSize, points) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val map = ViewMap(geometry, fittedRect(size, imageSize))
                val reach = 28.dp.toPx()
                val hit = points.indexOfFirst { (map.screen(it.x!!, it.y!!) - down.position).getDistance() <= reach }
                var last = down.position
                when (touchKind(down.position) { last = it }) {
                    Touch.TAP -> if (hit >= 0) vm.selectSelective(points[hit].id) else map.photo(down.position).let { (x, y) -> vm.addSelective(x, y) }
                    Touch.DRAG -> if (hit >= 0) {
                        val p = points[hit]
                        vm.selectSelective(p.id, toggle = false)
                        dragBy = last - down.position
                        followFinger(down.position) {
                            last = it
                            dragBy = it - down.position
                        }
                        val at = map.screen(p.x!!, p.y!!) + (last - down.position)
                        dragBy = Offset.Zero
                        map.photo(at).let { (x, y) -> vm.moveSelective(x, y) }
                    }
                    Touch.PHOTO -> {
                        val p = picked?.let { id -> points.firstOrNull { it.id == id } } ?: return@awaitEachGesture
                        // the pinch is the point's: its radius follows the fingers
                        var k = 1f
                        while (true) {
                            val ev = awaitPointerEvent()
                            if (ev.changes.none { it.pressed }) break
                            if (ev.changes.count { it.pressed } >= 2) {
                                k = (k * ev.calculateZoom()).coerceIn(0.05f, 20f)
                                pinchBy = k
                            }
                            ev.changes.forEach { it.consume() }
                        }
                        vm.setSelectiveRadius((p.radius ?: 0.12) * k)
                        pinchBy = 1f
                    }
                    Touch.HELD -> {}
                }
            }
        },
    ) {
        val map = ViewMap(geometry, fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize))
        points.forEach { p ->
            val selected = p.id == r.selectedPoint
            val at = map.screen(p.x!!, p.y!!) + if (selected) dragBy else Offset.Zero
            if (selected) {
                val radius = map.radius((p.radius ?: 0.12) * pinchBy)
                drawCircle(Color.Black.copy(alpha = 0.3f), radius, at, style = Stroke(3.dp.toPx()))
                drawCircle(Color.White.copy(alpha = 0.8f), radius, at, style = Stroke(1.5.dp.toPx()))
            }
            val dot = if (selected) 11.dp.toPx() else 9.dp.toPx()
            drawCircle(Color.Black.copy(alpha = 0.45f), dot + 1.5.dp.toPx(), at)
            drawCircle(if (selected) Lc.primaryBlue else Color.White, dot, at)
            drawCircle(Color.White, dot, at, style = Stroke(2.dp.toPx()))
        }
    }
}

// ------------------------------------------------------------------ Face

/**
 * Face's panel: Detect (the phone finds the faces, the engine makes their skin and eyes masks) and
 * Remove; then smooth skin, brighten face and brighten eyes, each a slider over all the faces.
 */
@Composable
fun FaceSheet(vm: AppViewModel, ed: EditorState, modifier: Modifier) {
    val r = ed.retouch
    val face = r.face
    Column(modifier) {
        LazyColumn(Modifier.sheetList(), contentPadding = PaddingValues(top = 8.dp, bottom = 12.dp)) {
            item(key = "buttons") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PanelButton(tr(R.string.rt_detect), LcIcon.Auto, enabled = !r.busy, modifier = Modifier.weight(1f, fill = false)) { vm.detectFaces() }
                    if (face != null) PanelIconButton(LcIcon.Trash, tr(R.string.rt_remove_face)) { vm.removeFaceRetouch() }
                }
            }
            item(key = "hint") {
                val found = r.facesFound
                RetouchHint(
                    when {
                        face == null -> tr(R.string.rt_face_hint)
                        found != null && found > 0 -> tr(R.string.rt_faces_found, found)
                        else -> tr(R.string.rt_face_retouched)
                    },
                )
            }
            if (face != null) {
                item(key = "smooth") {
                    RetouchSlider(ed, "face.smooth", tr(R.string.rt_smooth_skin), 0.0, 100.0, 35.0, face.smooth, onSet = { vm.setFaceAmount("smooth", it) }, onDone = { vm.retouchSliderDone() })
                }
                item(key = "light") {
                    RetouchSlider(ed, "face.light", tr(R.string.rt_face_light), 0.0, 100.0, 15.0, face.light, onSet = { vm.setFaceAmount("light", it) }, onDone = { vm.retouchSliderDone() })
                }
                item(key = "eyes") {
                    RetouchSlider(ed, "face.eyes", tr(R.string.rt_bright_eyes), 0.0, 100.0, 25.0, face.eyes, onSet = { vm.setFaceAmount("eyes", it) }, onDone = { vm.retouchSliderDone() })
                }
            }
        }
    }
}

/**
 * How a finger that just went down at [start] goes on: lifted still (a tap), moved past the slop
 * (a drag: [onMove] has where it is), joined by a second finger (the photo's), or held.
 */
private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.touchKind(start: Offset, onMove: (Offset) -> Unit): Touch =
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (true) {
            val ev = awaitPointerEvent()
            val c = ev.changes.firstOrNull() ?: return@withTimeoutOrNull Touch.TAP
            if (!c.pressed) return@withTimeoutOrNull Touch.TAP
            if (ev.changes.count { it.pressed } > 1 || c.isConsumed) return@withTimeoutOrNull Touch.PHOTO
            onMove(c.position)
            if ((c.position - start).getDistance() > viewConfiguration.touchSlop) {
                c.consume()
                return@withTimeoutOrNull Touch.DRAG
            }
        }
        @Suppress("UNREACHABLE_CODE")
        Touch.TAP
    } ?: Touch.HELD

/** Follow one finger until it's lifted (or a second one comes: the photo's), [onMove] at each move. */
private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.followFinger(start: Offset, onMove: (Offset) -> Unit) {
    while (true) {
        val ev = awaitPointerEvent()
        val c = ev.changes.firstOrNull() ?: break
        if (!c.pressed) break
        if (ev.changes.count { it.pressed } > 1 || c.isConsumed) break
        onMove(c.position)
        c.consume()
    }
}

/** The picture's rectangle [image] and photo map [g]: a picture point as the photo's, a picture length as a fraction of the long edge. */
class PictureMap(g: ViewGeometry, image: IntSize) {
    private val map = ViewMap(g, Rect(0f, 0f, image.width.toFloat(), image.height.toFloat()))
    private val long = map.radius(1.0).coerceAtLeast(1e-6f)

    fun photo(p: Offset): Pair<Double, Double> = map.photo(p)

    fun size(px: Float): Double = (px / long).toDouble()
}
