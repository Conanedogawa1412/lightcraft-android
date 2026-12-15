package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.R
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import org.json.JSONObject

// ------------------------------------------------------------------ ready-made variants

/** A ready-made setting of a tool: its name and the engine controls it sets. */
class Variant(@StringRes val labelRes: Int, val values: Map<String, Double>)

/** Engine controls set at once, as one step. */
fun AppViewModel.setControls(values: Map<String, Double>) {
    val v = JSONObject().apply { values.forEach { (k, x) -> put(k, x) } }
    toolEdit { it.execute("develop.set", JSONObject().put("values", v).toString()) }
}

/** A one-tap engine command of a tool (straighten, turn, flip). */
class ChipAction(@StringRes val labelRes: Int, val command: String, val params: String = "{}")

/**
 * A tool of engine sliders with ready-made variants (a row of chips over its sliders: a tap sets all
 * of a variant's values, the sliders then fine-tune them) and one-tap actions. The first variant is
 * set as the tool opens on a photo it hasn't changed yet.
 */
class VariantsTool(private val variants: List<Variant>, private val actions: List<ChipAction> = emptyList(), private val onOpen: ((AppViewModel, EditorState) -> Unit)? = null) : CustomTool {
    override fun open(vm: AppViewModel, ed: EditorState) {
        onOpen?.invoke(vm, ed)
        val first = variants.firstOrNull() ?: return
        val untouched = variants.flatMap { it.values.keys }.distinct().all { ed.control(it)?.isChanged != true }
        if (untouched) vm.setControls(first.values)
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        if (variants.isEmpty() && actions.isEmpty()) return
        LazyRow(Modifier.fillMaxWidth().height(44.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            items(variants, key = { "v${it.labelRes}" }) { v ->
                val on = v.values.all { (k, x) -> ed.control(k)?.let { abs(it.value - x) < 0.51 } == true }
                ToolChip(tr(v.labelRes), on = on) { vm.setControls(v.values) }
            }
            items(actions, key = { "a${it.labelRes}" }) { a ->
                ToolChip(tr(a.labelRes)) { vm.cropCommand(a.command, JSONObject(a.params), photo = a.command.startsWith("photo.")) }
            }
        }
    }
}

private fun v(@StringRes label: Int, vararg values: Pair<String, Double>) = Variant(label, mapOf(*values))

private val bwFilters = listOf(
    v(R.string.filter_neutral, "bw.red" to 0.0, "bw.orange" to 0.0, "bw.yellow" to 0.0, "bw.green" to 0.0, "bw.aqua" to 0.0, "bw.blue" to 0.0, "bw.purple" to 0.0, "bw.magenta" to 0.0),
    v(R.string.filter_red, "bw.red" to 50.0, "bw.orange" to 35.0, "bw.yellow" to 10.0, "bw.green" to -20.0, "bw.aqua" to -30.0, "bw.blue" to -45.0, "bw.purple" to -10.0, "bw.magenta" to 20.0),
    v(R.string.filter_orange, "bw.red" to 35.0, "bw.orange" to 50.0, "bw.yellow" to 25.0, "bw.green" to -10.0, "bw.aqua" to -25.0, "bw.blue" to -35.0, "bw.purple" to -10.0, "bw.magenta" to 10.0),
    v(R.string.filter_yellow, "bw.red" to 10.0, "bw.orange" to 30.0, "bw.yellow" to 50.0, "bw.green" to 15.0, "bw.aqua" to -10.0, "bw.blue" to -25.0, "bw.purple" to -15.0, "bw.magenta" to 0.0),
    v(R.string.filter_green, "bw.red" to -30.0, "bw.orange" to -10.0, "bw.yellow" to 30.0, "bw.green" to 50.0, "bw.aqua" to 25.0, "bw.blue" to -10.0, "bw.purple" to -20.0, "bw.magenta" to -25.0),
    v(R.string.filter_blue, "bw.red" to -40.0, "bw.orange" to -30.0, "bw.yellow" to -20.0, "bw.green" to 0.0, "bw.aqua" to 35.0, "bw.blue" to 50.0, "bw.purple" to 30.0, "bw.magenta" to 0.0),
)

/** The effects and creative tools (Tools › Effects, Creative), added to the catalogue. */
val effectTools: List<EditTool> = listOf(
    EditTool("glow", R.string.tool_glow, MdIcon.Flare, ToolCategory.EFFECTS, params = p2("fx.glow", "fx.glowRadius", "fx.glowWarmth"), custom = VariantsTool(listOf(
        v(R.string.var_soft, "fx.glow" to 35.0, "fx.glowRadius" to 20.0, "fx.glowWarmth" to 0.0),
        v(R.string.var_bright, "fx.glow" to 60.0, "fx.glowRadius" to 0.0, "fx.glowWarmth" to 0.0),
        v(R.string.var_warm, "fx.glow" to 45.0, "fx.glowRadius" to 10.0, "fx.glowWarmth" to 60.0),
        v(R.string.var_dreamy, "fx.glow" to 80.0, "fx.glowRadius" to 50.0, "fx.glowWarmth" to 20.0),
    ))),
    EditTool("tonal", R.string.tool_tonal_contrast, LcIcon.SectionDetail, ToolCategory.EFFECTS, params = p2("fx.tonalHigh", "fx.tonalMid", "fx.tonalLow"), custom = VariantsTool(listOf(
        v(R.string.var_soft, "fx.tonalHigh" to 25.0, "fx.tonalMid" to 25.0, "fx.tonalLow" to 25.0),
        v(R.string.var_medium, "fx.tonalHigh" to 50.0, "fx.tonalMid" to 50.0, "fx.tonalLow" to 50.0),
        v(R.string.var_strong, "fx.tonalHigh" to 80.0, "fx.tonalMid" to 80.0, "fx.tonalLow" to 80.0),
        v(R.string.var_fine_detail, "fx.tonalHigh" to 30.0, "fx.tonalMid" to 75.0, "fx.tonalLow" to 30.0),
    ))),
    EditTool("drama", R.string.tool_drama, MdIcon.HdrStrong, ToolCategory.EFFECTS, params = p2("fx.drama", "fx.dramaSaturation"), custom = VariantsTool(listOf(
        v(R.string.var_bright, "fx.drama" to 50.0, "fx.dramaSaturation" to 0.0),
        v(R.string.var_dark, "fx.drama" to 70.0, "fx.dramaSaturation" to -40.0),
        v(R.string.var_desaturated, "fx.drama" to 60.0, "fx.dramaSaturation" to -75.0),
        v(R.string.var_intense, "fx.drama" to 90.0, "fx.dramaSaturation" to 25.0),
    ))),
    EditTool("hdrlook", R.string.tool_hdr, MdIcon.HdrStrong, ToolCategory.EFFECTS, params = p2("fx.hdr", "fx.hdrDetail", "color.saturation"), custom = VariantsTool(listOf(
        v(R.string.var_natural, "fx.hdr" to 40.0, "fx.hdrDetail" to 0.0),
        v(R.string.var_detailed, "fx.hdr" to 60.0, "fx.hdrDetail" to -50.0),
        v(R.string.var_strong, "fx.hdr" to 85.0, "fx.hdrDetail" to 0.0),
        v(R.string.var_soft, "fx.hdr" to 50.0, "fx.hdrDetail" to 60.0),
    ))),
    EditTool("filmgrain", R.string.tool_film_grain, LcIcon.Film, ToolCategory.EFFECTS, params = listOf(ToolParam("grain.amount", R.string.amount), ToolParam("grain.size"), ToolParam("grain.roughness")), custom = VariantsTool(listOf(
        v(R.string.var_fine, "grain.amount" to 25.0, "grain.size" to 15.0, "grain.roughness" to 40.0),
        v(R.string.var_medium, "grain.amount" to 45.0, "grain.size" to 30.0, "grain.roughness" to 50.0),
        v(R.string.var_coarse, "grain.amount" to 65.0, "grain.size" to 60.0, "grain.roughness" to 70.0),
    ))),
    EditTool("vintage", R.string.tool_vintage, MdIcon.Style, ToolCategory.EFFECTS, params = p2("fx.vintage", "fx.vintageFade", "fx.vintageWarmth", "grain.amount", "vignette.amount"), custom = VariantsTool(listOf(
        v(R.string.var_seventies, "fx.vintage" to 70.0, "fx.vintageFade" to 40.0, "fx.vintageWarmth" to 40.0, "grain.amount" to 25.0, "vignette.amount" to -20.0),
        v(R.string.var_faded, "fx.vintage" to 60.0, "fx.vintageFade" to 70.0, "fx.vintageWarmth" to 10.0, "grain.amount" to 15.0, "vignette.amount" to -10.0),
        v(R.string.var_cold, "fx.vintage" to 60.0, "fx.vintageFade" to 30.0, "fx.vintageWarmth" to -50.0, "grain.amount" to 20.0, "vignette.amount" to -15.0),
        v(R.string.var_sepia, "fx.vintage" to 100.0, "fx.vintageFade" to 20.0, "fx.vintageWarmth" to 70.0, "grain.amount" to 30.0, "vignette.amount" to -30.0),
    ))),
    EditTool("retro", R.string.tool_retro, MdIcon.Flare, ToolCategory.EFFECTS, params = p2("fx.leaks", "fx.scratches", "fx.retroStyle", "fx.vintage"), custom = VariantsTool((0..3).map { k ->
        Variant(listOf(R.string.style_1, R.string.style_2, R.string.style_3, R.string.style_4)[k], mapOf("fx.leaks" to 60.0, "fx.scratches" to 30.0 + 10 * k, "fx.retroStyle" to k.toDouble(), "fx.vintage" to 30.0))
    })),
    EditTool("grunge", R.string.tool_grunge, LcIcon.SectionEffects, ToolCategory.EFFECTS, params = p2("fx.grunge", "fx.grungeStyle", "light.contrast"), custom = VariantsTool((0..3).map { k ->
        Variant(listOf(R.string.style_1, R.string.style_2, R.string.style_3, R.string.style_4)[k], mapOf("fx.grunge" to 70.0, "fx.grungeStyle" to k.toDouble() * 2, "light.contrast" to 20.0))
    })),
    EditTool("noir", R.string.tool_noir, MdIcon.BlackWhite, ToolCategory.EFFECTS, params = p2("light.contrast", "effects.clarity", "grain.amount", "vignette.amount", "light.exposure"), blackAndWhite = true, custom = VariantsTool(listOf(
        v(R.string.var_classic, "light.contrast" to 50.0, "effects.clarity" to 25.0, "grain.amount" to 25.0, "vignette.amount" to -35.0),
        v(R.string.var_hard, "light.contrast" to 80.0, "effects.clarity" to 50.0, "grain.amount" to 35.0, "vignette.amount" to -50.0),
        v(R.string.var_soft, "light.contrast" to 20.0, "effects.clarity" to 0.0, "grain.amount" to 15.0, "vignette.amount" to -20.0),
        v(R.string.var_grainy, "light.contrast" to 55.0, "effects.clarity" to 20.0, "grain.amount" to 70.0, "vignette.amount" to -40.0),
    ))),
    EditTool("double", R.string.tool_double_exposure, MdIcon.Compare, ToolCategory.CREATIVE, params = p2("fx.blend", "fx.blendScale", "fx.blendX", "fx.blendY"), custom = DoubleExposureTool),
    EditTool("text", R.string.tool_text, MdIcon.TextFields, ToolCategory.CREATIVE, params = p2("fx.textSize", "fx.textX", "fx.textY", "fx.textTransparency"), custom = TextTool),
    EditTool("frames", R.string.tool_frames, MdIcon.Frames, ToolCategory.CREATIVE, params = p2("fx.frameSize", "fx.frameDark"), custom = ChoiceTool("fx.frame", listOf(R.string.frame_none, R.string.frame_plain, R.string.frame_rounded, R.string.frame_double, R.string.frame_instant, R.string.frame_film, R.string.frame_soft), first = 1.0)),
    EditTool("canvas", R.string.tool_canvas, MdIcon.AspectRatio, ToolCategory.CREATIVE, params = p2("fx.canvas", "fx.canvasDark"), custom = ChoiceTool("fx.canvasMode", listOf(R.string.canvas_colour, R.string.canvas_blur, R.string.canvas_fill), first = 0.0, also = mapOf("fx.canvas" to 20.0))),
    EditTool("dust", R.string.tool_dust, MdIcon.Search, ToolCategory.RETOUCH, ToolKind.CUSTOM, custom = DustTool),
    EditTool("blemish", R.string.tool_blemish, MdIcon.Face, ToolCategory.RETOUCH, ToolKind.CUSTOM, custom = BlemishTool),
    EditTool("rotation", R.string.tool_rotation, MdIcon.CropRotate, ToolCategory.CREATIVE, params = listOf(ToolParam("crop.angle")), custom = VariantsTool(emptyList(), listOf(
        ChipAction(R.string.straighten_auto, "crop.autoStraighten"),
        ChipAction(R.string.rotate_90, "photo.rotateRight"),
        ChipAction(R.string.flip_h, "photo.flipHorizontal"),
        ChipAction(R.string.flip_v, "photo.flipVertical"),
    ))),
)

/** The black and white tool's colour filters. */
val bwTool = VariantsTool(bwFilters)

private fun p2(vararg ids: String) = ids.map { ToolParam(it) }

// ------------------------------------------------------------------ a choice among styles

/**
 * A tool whose engine control [control] is a style (frames, the canvas's fill): a chip per style
 * ([labels], the first is 0), then its sliders. [first] is set as the tool opens (with [also]) when
 * the style is still 0.
 */
class ChoiceTool(private val control: String, private val labels: List<Int>, private val first: Double, private val also: Map<String, Double> = emptyMap()) : CustomTool {
    override fun open(vm: AppViewModel, ed: EditorState) {
        val untouched = (ed.control(control)?.value ?: 0.0) == 0.0 && also.keys.all { ed.control(it)?.isChanged != true }
        if (untouched) vm.setControls(also + (control to first))
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        val current = ed.control(control)?.value?.toInt() ?: 0
        LazyRow(Modifier.fillMaxWidth().height(44.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            items(labels.indices.toList(), key = { it }) { i ->
                ToolChip(tr(labels[i]), on = i == current) { vm.setControls(mapOf(control to i.toDouble())) }
            }
        }
    }
}

// ------------------------------------------------------------------ double exposure

/**
 * Double exposure: a second photo of the library blended in (normal, screen, multiply, overlay,
 * lighten, darken), its opacity, scale and place. The photo is exported once, small, into the app's
 * files; the engine reads it at each render.
 */
object DoubleExposureTool : CustomTool {
    private val modes = listOf(R.string.blend_normal, R.string.blend_screen, R.string.blend_multiply, R.string.blend_overlay, R.string.blend_lighten, R.string.blend_darken)

    override fun open(vm: AppViewModel, ed: EditorState) {
        ed.toolState = null
        if ((ed.control("fx.blend")?.value ?: 0.0) <= 0.0) ed.toolState = "pick"
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        val current = ed.control("fx.blendMode")?.value?.toInt() ?: 0
        LazyRow(Modifier.fillMaxWidth().height(44.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            item { ToolChip(tr(R.string.choose_photo), on = true) { ed.toolState = "pick" } }
            items(modes.indices.toList(), key = { it }) { i -> ToolChip(tr(modes[i]), on = i == current) { vm.setControls(mapOf("fx.blendMode" to i.toDouble())) } }
        }
        if (ed.toolState == "pick") {
            OverlayHost(true) { PhotoPickerSheet(vm, onDismiss = { ed.toolState = null }) { p -> ed.toolState = null; vm.setBlendPhoto(p) } }
        }
    }
}

/** The library's photos in a grid, to pick one (double exposure). */
@Composable
fun PhotoPickerSheet(vm: AppViewModel, onDismiss: () -> Unit, onPick: (ai.storyteller.lightcraft.core.PhotoInfo) -> Unit) {
    LcOverlay(onDismiss, Alignment.BottomCenter) {
        Box(Modifier.fillMaxWidth().height(420.dp).clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)).background(Lc.bottomBar)) {
            androidx.compose.foundation.layout.Column {
                SheetHeading(tr(R.string.choose_photo))
                LazyVerticalGrid(GridCells.Adaptive(96.dp), contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(vm.photos.filter { it.id != vm.editor?.photoId }, key = { it.id.toLong() }) { p ->
                        val key = vm.thumbnailKey(p)
                        val thumb by produceState<ImageBitmap?>(vm.thumbnails.peek(key), key) { vm.thumbnail(p)?.let { value = it } }
                        Box(Modifier.aspectRatio(1f).background(Lc.cell).clickable(role = Role.Button) { onPick(p) }.semantics { contentDescription = p.fileName }) {
                            thumb?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()) }
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ text

/** Text: words typed over the photo; their font, colour, size, place and transparency. */
object TextTool : CustomTool {
    private val fonts = listOf(R.string.font_regular, R.string.font_bold, R.string.font_italic)

    /** Colour swatches: hue, saturation, darkness. */
    private val colours = listOf(
        Triple(0.0, 0.0, 0.0) to Color.White, Triple(0.0, 0.0, 100.0) to Color.Black, Triple(0.0, 85.0, 15.0) to Color(0xFFE53935),
        Triple(48.0, 90.0, 5.0) to Color(0xFFFDD835), Triple(210.0, 80.0, 15.0) to Color(0xFF1E88E5), Triple(130.0, 70.0, 30.0) to Color(0xFF43A047),
    )

    override fun open(vm: AppViewModel, ed: EditorState) {
        vm.launch {
            val text = vm.engineRead { JSONObject(execute("develop.get", "{}")).optJSONObject("creative")?.optString("text").orEmpty() }.orEmpty()
            ed.toolState = text
            if (text.isBlank()) setText(vm, tr(R.string.your_text), done = true).also { ed.toolState = tr(R.string.your_text) }
        }
    }

    private fun setText(vm: AppViewModel, text: String, done: Boolean) {
        vm.liveEdit("text", "Text") { execute("develop.merge", JSONObject().put("settings", JSONObject().put("creative", JSONObject().put("text", text))).put("label", "Text").toString()) }
        if (done) vm.liveDone()
    }

    @Composable
    override fun Extras(vm: AppViewModel, ed: EditorState) {
        val text = ed.toolState as? String ?: return
        OutlinedTextField(
            text,
            onValueChange = {
                ed.toolState = it
                setText(vm, it, done = false)
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { vm.liveDone() }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        )
        val font = ed.control("fx.textFont")?.value?.toInt() ?: 0
        LazyRow(Modifier.fillMaxWidth().height(44.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            items(fonts.indices.toList(), key = { "f$it" }) { i -> ToolChip(tr(fonts[i]), on = i == font) { vm.setControls(mapOf("fx.textFont" to i.toDouble())) } }
            items(colours, key = { "c${it.second.value}" }) { (hsd, swatch) ->
                Box(
                    Modifier.size(30.dp).clip(CircleShape).background(swatch).clickable(role = Role.Button) {
                        vm.setControls(mapOf("fx.textHue" to hsd.first, "fx.textSaturation" to hsd.second, "fx.textDark" to hsd.third))
                    },
                )
            }
        }
    }
}
