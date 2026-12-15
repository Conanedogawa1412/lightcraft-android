package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.R
import ai.storyteller.lightcraft.core.DevelopControl
import ai.storyteller.lightcraft.core.SliderTrack
import ai.storyteller.lightcraft.core.ViewGeometry
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull

// ------------------------------------------------------------------ the tools

/** Where a tool is listed in Tools: adjustments, retouching, effects, creative. */
enum class ToolCategory(@StringRes private val labelRes: Int) {
    ADJUST(R.string.cat_adjust),
    RETOUCH(R.string.cat_retouch),
    EFFECTS(R.string.cat_effects),
    CREATIVE(R.string.cat_creative);

    val label: String get() = tr(labelRes)
}

/**
 * How a tool works when it isn't a list of sliders: the editor's own screens (with their touches on
 * the photo: crop frame, masks, spots, the curve…) or a one-tap action.
 */
enum class ToolKind { SLIDERS, CROP, CURVE, MIX, GRADING, PROFILES, DEVELOP, OPTICS, MASKS, BRUSH, HEAL, STYLES, AUTO, CUSTOM }

/** A slider of a tool: an engine control (`light.exposure`…) and, if the engine's name won't do, the tool's own. */
class ToolParam(val control: String, @StringRes val labelRes: Int? = null)

/**
 * A tool of the editor, as Tools and Favorites list it: its name, icon and category, and either the
 * sliders it adjusts ([ToolKind.SLIDERS], the gestures on the photo choose and set them) or the
 * screen it opens. [group]: the engine's settings group that says it's applied, for the stack.
 */
class EditTool(
    val id: String,
    @StringRes private val labelRes: Int,
    val icon: Glyph,
    val category: ToolCategory,
    val kind: ToolKind = ToolKind.SLIDERS,
    val params: List<ToolParam> = emptyList(),
    val group: String? = null,
    val rawOnly: Boolean = false,
    /** A black and white tool: the treatment goes black and white as it opens. */
    val blackAndWhite: Boolean = false,
    /** A tool with values of its own (masks, red eye…) or touches of its own on the photo. */
    val custom: CustomTool? = null,
) {
    val label: String get() = tr(labelRes)
}

private fun p(vararg ids: String) = ids.map { ToolParam(it) }

/** Every tool, in the order Tools lists them (later phases add their own to the same list). */
val editTools: List<EditTool> = listOf(
    EditTool("basic", R.string.tool_basic, MdIcon.Tune, ToolCategory.ADJUST, params = p("light.exposure", "light.contrast", "light.highlights", "light.shadows", "light.whites", "light.blacks", "color.vibrance", "color.saturation")),
    EditTool("auto", R.string.auto, LcIcon.SectionAuto, ToolCategory.ADJUST, ToolKind.AUTO),
    EditTool("wb", R.string.white_balance, MdIcon.Thermostat, ToolCategory.ADJUST, params = p("wb.temp", "wb.tint")),
    EditTool("curves", R.string.curve, LcIcon.CurveLine, ToolCategory.ADJUST, ToolKind.CURVE, group = "toneCurve"),
    EditTool("mix", R.string.tool_mix, LcIcon.Grading, ToolCategory.ADJUST, ToolKind.MIX, group = "colorMixer"),
    EditTool("grading", R.string.color_grading, LcIcon.Grading, ToolCategory.ADJUST, ToolKind.GRADING, group = "colorGrading"),
    EditTool("details", R.string.details, LcIcon.SectionDetail, ToolCategory.ADJUST, params = p("detail.sharpenAmount", "detail.sharpenRadius", "detail.sharpenDetail", "detail.nrLuminance", "detail.nrColor")),
    EditTool("develop", R.string.develop, LcIcon.Camera, ToolCategory.ADJUST, ToolKind.DEVELOP, rawOnly = true),
    EditTool("profiles", R.string.profiles, MdIcon.AutoAwesomeMotion, ToolCategory.ADJUST, ToolKind.PROFILES, group = "profile"),
    // HDR editing: highlights above white for HDR screens (exported as Ultra HDR JPEG); the sliders set the SDR rendition
    EditTool("hdr", R.string.tool_hdr_edit, MdIcon.HdrStrong, ToolCategory.ADJUST, params = p("hdr.maxEv", "hdr.sdrBrightness", "hdr.sdrContrast", "hdr.sdrHighlights", "hdr.sdrShadows", "hdr.sdrWhites"), custom = VariantsTool(emptyList(), listOf(
        ChipAction(R.string.on, "develop.hdr", "{\"enabled\":true}"),
        ChipAction(R.string.off, "develop.hdr", "{\"enabled\":false}"),
    ))),
    EditTool("optics", R.string.optics, LcIcon.SectionOptics, ToolCategory.ADJUST, ToolKind.OPTICS, group = "optics"),
    EditTool("crop", R.string.tool_crop, MdIcon.CropRotate, ToolCategory.ADJUST, ToolKind.CROP, group = "crop"),
    EditTool("perspective", R.string.tool_perspective, LcIcon.AngleGrid, ToolCategory.ADJUST, params = listOf(ToolParam("geometry.vertical"), ToolParam("geometry.horizontal"), ToolParam("geometry.rotate"), ToolParam("geometry.aspect"), ToolParam("geometry.scale"))),
    EditTool("heal", R.string.tool_heal, LcIcon.ToolRemove, ToolCategory.RETOUCH, ToolKind.HEAL, group = "spots"),
    EditTool("brush", R.string.brush, LcIcon.Pencil, ToolCategory.RETOUCH, ToolKind.BRUSH, group = "masks"),
    EditTool("masks", R.string.masks, LcIcon.ToolMasking, ToolCategory.RETOUCH, ToolKind.MASKS, group = "masks"),
    EditTool("structure", R.string.tool_structure, LcIcon.SectionEffects, ToolCategory.EFFECTS, params = listOf(ToolParam("effects.texture", R.string.tool_structure), ToolParam("effects.clarity"), ToolParam("effects.dehaze"))),
    EditTool("redeye", R.string.tool_red_eye, MdIcon.Eye, ToolCategory.RETOUCH, ToolKind.CUSTOM, custom = RedEyeTool),
    EditTool("selective", R.string.tool_selective, MdIcon.CenterFocus, ToolCategory.RETOUCH, ToolKind.CUSTOM, custom = ControlPointsTool),
    EditTool("face", R.string.tool_face, MdIcon.Face, ToolCategory.RETOUCH, ToolKind.CUSTOM, custom = FaceTool),
    EditTool("vignette", R.string.vignette, MdIcon.Vignette, ToolCategory.EFFECTS, ToolKind.CUSTOM, custom = VignetteTool),
    EditTool("lensblur", R.string.tool_lens_blur, MdIcon.BlurOn, ToolCategory.EFFECTS, params = p("lensBlur.amount", "lensBlur.size", "lensBlur.transition", "lensBlur.vignette", "lensBlur.bokeh"), custom = LensBlurTool),
    EditTool("grain", R.string.grain, LcIcon.Film, ToolCategory.EFFECTS, params = listOf(ToolParam("grain.amount", R.string.amount), ToolParam("grain.size"), ToolParam("grain.roughness"))),
    EditTool("bw", R.string.tool_black_and_white, MdIcon.BlackWhite, ToolCategory.EFFECTS, params = p("bw.red", "bw.orange", "bw.yellow", "bw.green", "bw.aqua", "bw.blue", "bw.purple", "bw.magenta"), blackAndWhite = true, custom = bwTool),
) + effectTools

/** The tools a new install shows in Favorites, until the person picks their own. */
val defaultFavorites = listOf("basic", "crop", "wb", "details", "heal", "vignette")

/** Tools that apply to [ed]'s photo (Develop only for a raw). */
fun toolsFor(ed: EditorState): List<EditTool> = editTools.filter { !it.rawOnly || ed.info.raw }

/** The engine control a tool's slider reads: a rendered file's Temp is relative (`wb.tempRel`). */
fun EditorState.paramControl(param: ToolParam): DevelopControl? =
    control(param.control) ?: if (param.control == "wb.temp") control("wb.tempRel") else null

/** A tool's slider's name: the tool's own, else the engine's, translated. */
fun ToolParam.label(c: DevelopControl?): String = labelRes?.let(::tr) ?: engineText(c?.label ?: control)

/**
 * One slider of an open tool, whatever holds its value: an engine control, or a tool's own value
 * (a mask's adjustment, a red eye's size…). [change] runs while the finger moves, [finish] once it
 * lifts, [reset] on a double tap.
 */
class PanelParam(
    val key: String,
    val label: String,
    val control: DevelopControl,
    val change: (Double) -> Unit,
    val finish: () -> Unit,
    val reset: () -> Unit,
)

/** A tool's own value as a slider: a stand-in engine control the slider can draw. */
fun virtualControl(key: String, label: String, value: Double, min: Double, max: Double, default: Double = 0.0, step: Double = 1.0, decimals: Int = 0, track: SliderTrack = SliderTrack.Centered) =
    DevelopControl(key, label, "", "", min, max, default, step, decimals.toUByte(), value, track)

/**
 * A tool with values or touches of its own: red eye, control points, face, the masked vignette,
 * the lens blur's zone. It opens as a tool of sliders does (cancel takes back everything it did).
 */
interface CustomTool {
    /** Get ready as the tool opens (find faces, read the eyes…). */
    fun open(vm: AppViewModel, ed: EditorState) {}

    /** Its sliders (a tool of engine controls with only touches of its own returns none and keeps the controls). */
    fun params(vm: AppViewModel, ed: EditorState): List<PanelParam>? = null

    /** Buttons over the sliders (detect, add, delete, the zone's shape…). */
    @Composable
    fun Extras(vm: AppViewModel, ed: EditorState) {}

    /** Whether the photo's touches are the tool's own (else: the sliders' gestures). */
    val hasOverlay: Boolean get() = false

    @Composable
    fun Overlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: androidx.compose.ui.unit.IntSize, modifier: Modifier) {}

    /** Whether it has changed the photo (for the stack), and how it is taken off. */
    fun applied(vm: AppViewModel, ed: EditorState): Boolean = false

    fun delete(vm: AppViewModel, ed: EditorState) {}
}

/** The sliders an open tool shows: its own, else its engine controls. */
fun panelParams(vm: AppViewModel, ed: EditorState, tool: EditTool): List<PanelParam> =
    tool.custom?.params(vm, ed) ?: tool.params.mapNotNull { param ->
        val c = ed.paramControl(param) ?: return@mapNotNull null
        PanelParam(c.id, param.label(c), c, change = { vm.onControlChange(c, it) }, finish = vm::onControlChangeFinished, reset = { vm.resetControl(c) })
    }

// ------------------------------------------------------------------ the bar under the photo

/**
 * The editor's bar with no tool open: Styles (the presets), Favorites in the middle (the tools
 * picked by a long press, shown above) and Tools (every tool, by category).
 */
@Composable
fun ShellBar(vm: AppViewModel, ed: EditorState) {
    Column(Modifier.fillMaxWidth().background(Lc.toolRows)) {
        if (ed.shellTab == "favorites") FavoritesRow(vm, ed)
        Row(Modifier.fillMaxWidth().height(60.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            ShellTab(MdIcon.Style, tr(R.string.tab_styles), selected = false) { vm.openTool(editStyles) }
            ShellTab(MdIcon.Star, tr(R.string.tab_favorites), selected = ed.shellTab == "favorites") { ed.shellTab = if (ed.shellTab == "favorites") "" else "favorites" }
            ShellTab(MdIcon.Tune, tr(R.string.tab_tools), selected = false) { ed.toolsSheet = true }
        }
    }
}

/** Styles: the presets, opened from the bar (not listed in Tools). */
val editStyles = EditTool("styles", R.string.tab_styles, MdIcon.Style, ToolCategory.ADJUST, ToolKind.STYLES)

@Composable
private fun ShellTab(icon: Glyph, label: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.width(96.dp).height(56.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Tab, onClick = onClick).padding(top = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        GlyphIcon(icon, null, tint = if (selected) Lc.highlight else Lc.toolIcon, size = 24.dp)
        FitText(label, color = if (selected) Lc.highlight else Lc.toolLabel, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp))
    }
}

/** The favourite tools in a row (a long press takes one out); a hint when there's none. */
@Composable
private fun FavoritesRow(vm: AppViewModel, ed: EditorState) {
    val tools = vm.favorites.mapNotNull { id -> toolsFor(ed).firstOrNull { it.id == id } }
    if (tools.isEmpty()) {
        Text(tr(R.string.favorites_hint), color = Lc.toolLabel, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(16.dp))
        return
    }
    LazyRow(Modifier.fillMaxWidth().height(76.dp), contentPadding = PaddingValues(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
        items(tools, key = { it.id }) { t -> ToolTile(vm, t, favorite = true) }
    }
}

/** A tool's tile: its icon over its name (one line that fits); a tap opens it, a long press makes it a favourite or not. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ToolTile(vm: AppViewModel, tool: EditTool, favorite: Boolean, width: Dp = 72.dp, onOpened: () -> Unit = {}) {
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier
            .width(width)
            .height(72.dp)
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(
                role = Role.Button,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    vm.toggleFavorite(tool.id)
                },
            ) {
                onOpened()
                vm.openTool(tool)
            },
    ) {
        Column(Modifier.fillMaxSize().padding(top = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            GlyphIcon(tool.icon, null, tint = Lc.toolIcon, size = 26.dp)
            FitText(tool.label, color = Lc.toolLabel, fontSize = 12.sp, modifier = Modifier.fillMaxWidth().padding(top = 6.dp, start = 3.dp, end = 3.dp))
        }
        if (favorite) MdIcon(MdIcon.Star, tr(R.string.tab_favorites), tint = Lc.star, size = 12.dp, modifier = Modifier.align(Alignment.TopEnd).padding(5.dp))
    }
}

/** Tools: every tool by category, as tiles; a long press adds a tool to Favorites (or takes it out). */
@Composable
fun ToolsSheet(vm: AppViewModel, ed: EditorState, onDismiss: () -> Unit) {
    LcSheet(onDismiss) {
        Text(tr(R.string.favorites_hint), color = Lc.textDim, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        for (category in ToolCategory.entries) {
            val tools = toolsFor(ed).filter { it.category == category }
            if (tools.isEmpty()) continue
            SheetHeading(category.label)
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.Start) {
                tools.forEach { t -> ToolTile(vm, t, favorite = t.id in vm.favorites, width = 84.dp, onOpened = onDismiss) }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

// ------------------------------------------------------------------ a tool of sliders

/**
 * An open tool of sliders, under the photo: its sliders in a row (a tap picks one, a double tap
 * resets it), the picked one's slider (its label's double tap resets it too), then ✕ (cancel the
 * tool: every change since it opened goes) and ✓ (keep them), the tool's name between.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ParamToolPanel(vm: AppViewModel, ed: EditorState, tool: EditTool, modifier: Modifier = Modifier) {
    val params = panelParams(vm, ed, tool)
    val index = ed.paramIndex.coerceIn(0, (params.size - 1).coerceAtLeast(0))
    val current = params.getOrNull(index)
    Column(modifier.fillMaxWidth().background(Lc.toolRows)) {
        tool.custom?.Extras(vm, ed)
        val list = rememberLazyListState()
        LaunchedEffect(index) { if (params.isNotEmpty()) list.animateScrollToItem((index - 1).coerceAtLeast(0)) }
        LazyRow(state = list, modifier = Modifier.fillMaxWidth().height(52.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            itemsIndexed(params, key = { _, it -> it.key }) { i, param ->
                val c = param.control
                val on = i == index
                Column(
                    Modifier
                        .widthIn(min = 64.dp, max = 120.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (on) Lc.sectionChosen else Color.Transparent)
                        .border(1.dp, if (on) Lc.highlight else Lc.panelButtonBorder, RoundedCornerShape(18.dp))
                        .combinedClickable(role = Role.Tab, onDoubleClick = param.reset) { ed.paramIndex = i }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    FitText(param.label, color = if (on) Lc.panelText else Lc.panelTextSoft, fontSize = 12.sp)
                    Text(c.format(c.value), color = if (c.isChanged) Lc.highlight else Lc.panelTextDim, fontFamily = Inter, fontSize = 11.sp, maxLines = 1)
                }
            }
        }
        if (current != null) {
            DevelopSlider(current.control, onChange = current.change, onFinished = current.finish, onReset = current.reset, label = current.label)
        }
        ToolActionBar(tool.label, onCancel = vm::cancelTool, onApply = vm::applyTool)
    }
}

/** ✕ at left, the tool's name in the middle, ✓ at right: the foot of every open tool. */
@Composable
fun ToolActionBar(title: String, onCancel: () -> Unit, onApply: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BarButton(MdIcon.Close, tr(R.string.cancel), size = 48.dp, tint = Lc.panelText, onClick = onCancel)
        FitText(title, color = Lc.panelText, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        BarButton(MdIcon.Check, tr(R.string.apply), size = 48.dp, tint = Lc.panelText, onClick = onApply)
    }
}

/**
 * The gestures of a tool of sliders on the photo: drag up or down to choose the slider (the list
 * shows, the chosen one lit), left or right to set its value (its name and value at the top), a
 * touch held still to see the photo before its edits. Two fingers are the photo's (zoom and move).
 * A light tick as the value passes its default and as the slider changes.
 */
@Composable
fun ToolGestureLayer(vm: AppViewModel, ed: EditorState, tool: EditTool, modifier: Modifier = Modifier) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val slop = LocalViewConfiguration.current.touchSlop
    val longPress = LocalViewConfiguration.current.longPressTimeoutMillis
    val rowHeight = with(density) { 44.dp.toPx() }
    // the slider list while a vertical drag chooses one (the index lit), else null
    var choosing by remember { mutableStateOf<Int?>(null) }
    Box(
        modifier.pointerInput(tool.id) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val params = panelParams(vm, ed, tool)
                if (params.isEmpty()) return@awaitEachGesture
                var mode = 0 // 0 undecided, 1 value, 2 choosing, 3 before
                var total = androidx.compose.ui.geometry.Offset.Zero
                var startPos = 0f
                var startIndex = 0
                var lastSide = 0
                val held = withTimeoutOrNull(longPress) {
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.count { it.pressed } >= 2) return@withTimeoutOrNull false
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                        if (!c.pressed) return@withTimeoutOrNull false
                        total += c.positionChange()
                        if (total.getDistance() > slop) return@withTimeoutOrNull true
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                }
                when (held) {
                    null -> mode = 3 // held still: the photo before its edits
                    false -> return@awaitEachGesture
                    true -> mode = if (abs(total.x) >= abs(total.y)) 1 else 2
                }
                val pIndex = ed.paramIndex.coerceIn(0, params.size - 1)
                val control = params[pIndex].control
                when (mode) {
                    3 -> vm.showBefore(true)
                    1 -> {
                        startPos = SliderScale.of(control).position(control.value)
                        lastSide = sign(control.value - control.defaultValue)
                    }
                    2 -> {
                        startIndex = ed.paramIndex.coerceIn(0, params.size - 1)
                        choosing = startIndex
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                }
                val width = size.width.toFloat().coerceAtLeast(1f)
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Main)
                    if (ev.changes.count { it.pressed } >= 2) break
                    val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!c.pressed) break
                    val d = c.positionChange()
                    total += d
                    when (mode) {
                        1 -> {
                            c.consume()
                            val param = panelParams(vm, ed, tool).getOrNull(pIndex) ?: break
                            val live = param.control
                            val scale = SliderScale.of(live)
                            // the whole width is the whole range
                            val v = scale.value(startPos + (total.x / width) * 1.0f, live.step)
                            if (v != live.value) {
                                val side = sign(v - live.defaultValue)
                                if (side != lastSide) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    lastSide = side
                                }
                                param.change(v)
                                ed.barPill = "${param.label}  ${live.format(v)}"
                            }
                        }
                        2 -> {
                            c.consume()
                            val i = (startIndex + (total.y / rowHeight).roundToInt()).coerceIn(0, params.size - 1)
                            if (i != choosing) {
                                choosing = i
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    }
                }
                when (mode) {
                    1 -> {
                        params.getOrNull(pIndex)?.finish?.invoke()
                        ed.barPill = null
                    }
                    2 -> {
                        choosing?.let { chosen -> ed.paramIndex = chosen }
                        choosing = null
                    }
                    3 -> vm.showBefore(false)
                }
            }
        },
    ) {
        val shown = choosing
        if (shown != null) {
            val params = panelParams(vm, ed, tool)
            Column(Modifier.align(Alignment.Center).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.75f)).padding(vertical = 6.dp)) {
                params.forEachIndexed { i, param ->
                    val c = param.control
                    Row(
                        Modifier.width(220.dp).height(44.dp).background(if (i == shown) Lc.primary else Color.Transparent).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FitText(param.label, color = Color.White, fontSize = 15.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Start, modifier = Modifier.weight(1f))
                        Text(c.format(c.value), color = Color.White.copy(alpha = 0.8f), fontFamily = Inter, fontSize = 13.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

private fun sign(v: Double) = when {
    v > 1e-9 -> 1
    v < -1e-9 -> -1
    else -> 0
}

// ------------------------------------------------------------------ the editor's own screens, from a tool

/** ✕ and ✓ for a tool that opened one of the editor's own screens (its touches on the photo stay its own). */
@Composable
fun LegacyToolBar(vm: AppViewModel, ed: EditorState) {
    val tool = ed.legacyTool ?: return
    Column(Modifier.fillMaxWidth().background(Lc.toolRows)) {
        ToolActionBar(tool.label, onCancel = vm::cancelTool, onApply = vm::applyTool)
    }
}

// ------------------------------------------------------------------ the stack of edits

/** One tool in the stack: applied, hidden (its values kept aside) or not. */
class StackItem(val tool: EditTool, val hidden: Boolean)

/**
 * The stack of edits (the top bar's layers button): the tools applied to the photo, in the order
 * they were applied. A tap reopens one; the eye hides it (its values set aside, and back again); the
 * bin takes it off.
 */
@Composable
fun EditStackSheet(vm: AppViewModel, ed: EditorState, onDismiss: () -> Unit) {
    LaunchedEffect(ed.photoId) { vm.refreshStack() }
    LcSheet(onDismiss) {
        SheetHeading(tr(R.string.edit_stack))
        SheetDivider()
        val items = vm.stackItems(ed)
        if (items.isEmpty()) {
            Text(tr(R.string.edit_stack_empty), color = Lc.textDim, fontFamily = Inter, fontSize = 14.sp, modifier = Modifier.padding(16.dp))
        }
        items.forEachIndexed { i, item ->
            Row(
                Modifier.fillMaxWidth().height(52.dp).clickable(role = Role.Button) {
                    onDismiss()
                    vm.openTool(item.tool)
                }.padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${i + 1}", color = Lc.textDim, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.width(22.dp))
                GlyphIcon(item.tool.icon, null, tint = if (item.hidden) Lc.textDisabled else Lc.text, size = 22.dp)
                Spacer(Modifier.width(14.dp))
                Text(item.tool.label, color = if (item.hidden) Lc.textDisabled else Lc.text, fontFamily = Inter, fontSize = 15.sp, maxLines = 1, modifier = Modifier.weight(1f))
                if (vm.canHide(item.tool)) {
                    BarButton(if (item.hidden) MdIcon.VisibilityOff else MdIcon.Visibility, tr(if (item.hidden) R.string.show else R.string.hide), size = 44.dp, tint = Lc.text) { vm.setToolHidden(item.tool, !item.hidden) }
                }
                BarButton(MdIcon.Delete, tr(R.string.delete), size = 44.dp, tint = Lc.text) { vm.deleteTool(item.tool) }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** A round button with an icon, for the photo's own overlays (red eye, points). */
@Composable
fun RoundIconButton(icon: Glyph, description: String, size: Dp = 40.dp, onClick: () -> Unit) {
    Box(
        Modifier.size(size).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { GlyphIcon(icon, null, tint = Color.White, size = size * 0.55f) }
}
