package ai.storyteller.lightcraft.ui

import androidx.annotation.StringRes
import ai.storyteller.lightcraft.R
import ai.storyteller.lightcraft.LightcraftApplication
import ai.storyteller.lightcraft.core.AlbumInfo
import ai.storyteller.lightcraft.core.Choice
import ai.storyteller.lightcraft.core.CropFrame
import ai.storyteller.lightcraft.core.DevelopControl
import ai.storyteller.lightcraft.core.DevelopState
import ai.storyteller.lightcraft.core.EditHistory
import ai.storyteller.lightcraft.core.ImageHistogram
import ai.storyteller.lightcraft.core.ImageSize
import ai.storyteller.lightcraft.core.ImportReport
import ai.storyteller.lightcraft.core.LibraryOverview
import ai.storyteller.lightcraft.core.MaskInfo
import ai.storyteller.lightcraft.core.MaskOverlay
import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.core.PresetInfo
import ai.storyteller.lightcraft.core.ProfileEntry
import ai.storyteller.lightcraft.core.SpotInfo
import ai.storyteller.lightcraft.core.ToneCurveInfo
import ai.storyteller.lightcraft.core.ViewGeometry
import ai.storyteller.lightcraft.core.ViewTransform
import ai.storyteller.lightcraft.core.ChipUse
import ai.storyteller.lightcraft.core.PresentedView
import ai.storyteller.lightcraft.engine.NativeSurface
import android.view.Choreographer
import android.view.Surface
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import ai.storyteller.lightcraft.core.engineVersion
import ai.storyteller.lightcraft.core.whiteBalanceModes
import ai.storyteller.lightcraft.engine.DeviceAccess
import ai.storyteller.lightcraft.engine.DeviceMedia
import ai.storyteller.lightcraft.engine.DevicePhoto
import ai.storyteller.lightcraft.engine.ChipWork
import ai.storyteller.lightcraft.engine.Engine
import ai.storyteller.lightcraft.engine.PhotoFiles
import ai.storyteller.lightcraft.engine.DraftBitmaps
import ai.storyteller.lightcraft.engine.toImageBitmap
import android.app.Application
import android.net.Uri
import android.os.StatFs
import android.util.LruCache
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A draft's first pixel budget (about 0.35 MP): what a slider drag renders at each move, adapted as it goes. */
private const val DRAFT_PIXELS = 350_000f

/** The draft budget's bounds: it shrinks on a slow phone and grows on a fast one, between these. */
private const val DRAFT_PIXELS_MIN = 120_000f
private const val DRAFT_PIXELS_MAX = 700_000f

/**
 * What a draft may take (engine and bitmap, ms) for the photo to follow the finger at 60 frames a second:
 * a frame is 16.7 ms and the screen needs the rest for drawing.
 */
private const val DRAFT_TARGET_MS = 12f

/**
 * Drawn by the GPU straight into the view (no bitmap), a draft may be as sharp as the view itself:
 * the budget grows up to the view's whole size while the render stays under [DRAFT_TARGET_GPU_MS]
 * (a frame at 120 Hz is 8.3 ms).
 */
private const val DRAFT_PIXELS_MAX_GPU = 4_000_000f
private const val DRAFT_TARGET_GPU_MS = 7f

/** A picture asked for and not on screen this long after (ms): the GPU view is given up for Compatibility. */
private const val PRESENT_DEADLINE_MS = 2000L

/** Pictures in a row the GPU could not put on screen before the view is given up for Compatibility. */
private const val PRESENT_FAILURES_MAX = 3

/** One render's timings, as the editor's render timings show them (Preferences › Show render timings). */
class RenderStats(
    val draft: Boolean,
    val width: Int,
    val height: Int,
    /** The engine's render (ms), the call included. */
    val engineMs: Float,
    /** Turning its pixels into the bitmap shown (ms). */
    val bitmapMs: Float,
    /** Drafts shown in the last second of a drag. */
    val fps: Int,
    /** The draft budget now (pixels). */
    val draftBudget: Int,
    /** Drawn by the GPU into the view: the upload of CPU pixels (0 when the render stayed on the GPU) and the drawing (ms); null: a bitmap. */
    val uploadMs: Float? = null,
    val presentMs: Float? = null,
    /** The render stayed on the GPU from start to screen. */
    val direct: Boolean = false,
    /** Pictures really put on screen: by the GPU since its surface came (GPU direct), or bitmaps shown (Compatibility). */
    val framesShown: Long = 0,
    /** The slider and value the picture on screen was rendered with (null: no slider moved yet). */
    val shownValue: String? = null,
    /** Each role's chip or cores, the render thread's time, ADPF and the heat (one line each). */
    val roles: List<String> = emptyList(),
)

/** A snackbar message, with an optional action. */
class UiMessage(val text: String, val actionLabel: String? = null, val action: (() -> Unit)? = null)

/**
 * The editor's main tools along the bottom, the reference app's row. Labelled, a tool is as wide as
 * the reference's (its label and 17.5 dp, at least 53.5 dp), so they land on its bounds.
 */
enum class MainTool(@StringRes private val labelRes: Int, val icon: Glyph) {
    ACTIONS(R.string.actions, MdIcon.AutoFixHigh),
    PRESETS(R.string.tool_presets, LcIcon.ToolPresets),
    CROP(R.string.crop, MdIcon.CropRotate),
    EDIT(R.string.edit, LcIcon.Sliders),
    MASKING(R.string.masking, LcIcon.ToolMasking),
    REMOVE(R.string.remove, LcIcon.ToolRemove);

    /** Its name in the app's language, read when shown. */
    val label: String get() = tr(labelRes)
}

/**
 * Actions' row, where Edit's sections go: one-tap edits. The reference's others (enhance, subject,
 * background) need AI models the phone doesn't have; rating is More › Info and rating, as there.
 */
enum class QuickAction(@StringRes private val labelRes: Int, val icon: Glyph) {
    AUTO(R.string.auto, LcIcon.SectionAuto),
    FIX_ANGLE(R.string.tool_fix_angle, LcIcon.AngleGrid);

    /** Its name in the app's language, read when shown. */
    val label: String get() = tr(labelRes)
}

/** Edit's sections, the row above the tools when Edit is open. */
enum class EditSection(@StringRes private val labelRes: Int, val icon: Glyph, val sections: List<String>) {
    AUTO(R.string.auto, LcIcon.SectionAuto, emptyList()),
    /** Raws only: the desktop's raw development in one panel (white balance, tone, profile, detail, lens, calibration). */
    DEVELOP(R.string.develop, LcIcon.Camera, listOf("light", "profile", "detail", "optics", "calibration")),
    LIGHT(R.string.light, MdIcon.LightMode, listOf("light", "curve")),
    COLOR(R.string.color, MdIcon.Thermostat, listOf("color", "mixer", "bwMix", "grading")),
    EFFECTS(R.string.effects, LcIcon.SectionEffects, listOf("effects", "vignette", "grain")),
    DETAIL(R.string.detail, LcIcon.SectionDetail, listOf("detail")),
    OPTICS(R.string.optics, LcIcon.SectionOptics, listOf("optics")),
    PROFILES(R.string.profiles, MdIcon.AutoAwesomeMotion, listOf("profile"));

    /** Its name in the app's language, read when shown. */
    val label: String get() = tr(labelRes)
}

/** Edit's sections for [ed]'s photo: Develop only for a raw. */
fun editSections(ed: EditorState): List<EditSection> =
    EditSection.entries.filter { it != EditSection.DEVELOP || ed.info.raw }

/** A photo opened from the phone's gallery: which, and whether this visit added its copy to the library. */
class DeviceOrigin(val photo: DevicePhoto, val added: Boolean)

/** The editor, for the photo being edited ([device]: opened from the Device tab). */
@Stable
/** Apply from previous's Basics: the basic adjustments (white balance, tone and presence), as settings groups. */
private val BASIC_GROUPS = listOf("treatment", "profile", "whiteBalance", "light", "color", "effects")

/** The long edge of a choice's preview in the Reset and Apply from previous menus (px). */
private const val CHOICE_EDGE = 180

class EditorState(val photoId: ULong, info: PhotoInfo, val device: DeviceOrigin? = null) {
    var info by mutableStateOf(info)
    var controls by mutableStateOf<List<DevelopControl>>(emptyList())
    var state by mutableStateOf<DevelopState?>(null)

    /** The open main tool (none: just the photo and the tool row). */
    var tool by mutableStateOf<MainTool?>(null)

    /** Actions' open panel (Rate's), if any. */
    var action by mutableStateOf<QuickAction?>(null)

    /** Edit's open section (none: just its row of sections). */
    var section by mutableStateOf<EditSection?>(null)

    /** Profiles is a mode with Cancel and Apply: the profile it started from, to go back to. */
    var profileFrom by mutableStateOf<String?>(null)

    /** A panel's sub-panel: `curve` (Light), `mix` and `grading` (Color). */
    var sub by mutableStateOf<String?>(null)
    var detailTab by mutableStateOf("sharpening")

    /** Light › Curve: the channel shown (`parametric`, `master`, `red`, `green`, `blue`), the curves, the points while a finger moves one. */
    var curveChannel by mutableStateOf("master")
    var curve by mutableStateOf<ToneCurveInfo?>(null)
    var liveCurve by mutableStateOf<List<Pair<Double, Double>>?>(null)
    var effectsTab by mutableStateOf("effects")

    /** Develop's open tab (raws): `wb`, `tone`, `profile`, `detail`, `lens` or `calibration`. */
    var developTab by mutableStateOf("wb")

    /** The white balance selector is armed: the next tap on the photo picks a neutral spot. */
    var pickingWb by mutableStateOf(false)

    /** Targeted adjustment is on: a vertical drag on the photo moves `curve` (Light › Curve) or the mixer's `hue`, `sat` or `lum` (Color › Mix) there. */
    var targeting by mutableStateOf<String?>(null)

    /** Crop mode: the crop as the engine has it and the panel's tab. */
    var crop by mutableStateOf<CropFrame?>(null)
    var cropTab by mutableStateOf("aspect")

    /**
     * A crop frame waiting for its picture: after a turn, flip or Upright the frame takes the view
     * render asked for at [pendingCropSeq] or later, so the two show together in one frame (an old
     * picture under the new frame showed at the wrong size for a moment).
     */
    var pendingCrop: CropFrame? = null
    var pendingCropSeq = 0L

    /** The social format last picked (`ig.story`…): its name is the pill's while the crop keeps its shape. */
    var cropFormat by mutableStateOf<String?>(null)

    /** Where the history was as a mode (Crop, Profiles) opened: its Cancel takes back every step after it. */
    internal var modeMark: ULong? = null

    /** The tool open before Crop (a mode): Crop's Apply and Cancel go back to it, as the reference's. */
    internal var toolBeforeCrop: MainTool? = null

    /** Guided Upright's guides as the crop view shows them (x0, y0, x1, y1 each, normalized). */
    var guides by mutableStateOf<List<Double>>(emptyList())

    /** Remove: the spots, the one picked, the view ↔ photo map and the brush. */
    var spots by mutableStateOf<List<SpotInfo>>(emptyList())
    var selectedSpot by mutableStateOf<Int?>(null)

    /** The picked spot's menu (a long press on a spot, or a tap on the picked one). */
    var spotMenu by mutableStateOf(false)
    var geometry by mutableStateOf<ViewGeometry?>(null)
    var removeMode by mutableStateOf("remove")
    var brushSize by mutableFloatStateOf(0.025f)
    var brushFeather by mutableFloatStateOf(50f)
    var brushOpacity by mutableFloatStateOf(100f)

    /** Masking: the masks, the one being edited, what its panel shows (`new`, `mask`, or a section: `light`…), the brush. */
    var masks by mutableStateOf<List<MaskInfo>>(emptyList())
    var selectedMask by mutableStateOf<UInt?>(null)

    /** The part of the edited mask its handles and tools edit (an index of its parts; −1: the mask itself). */
    var maskPart by mutableIntStateOf(0)
    var maskSection by mutableStateOf<String?>(null)
    var maskErase by mutableStateOf(false)
    var maskBrushSize by mutableFloatStateOf(0.03f)
    // the reference's brush defaults: fully feathered, half flow
    var maskBrushFeather by mutableFloatStateOf(100f)
    var maskBrushFlow by mutableFloatStateOf(50f)

    /** The mask tinted over the photo (the top bar's toggle). */
    var showMaskOverlay by mutableStateOf(false)

    /** The masking options sheet (the top bar's More while Masking is open). */
    var maskOptions by mutableStateOf(false)

    /** Masking's sheet over the editor: `new` (create a mask) or `list` (the photo's masks), if open. */
    var maskPicker by mutableStateOf<String?>(null)

    /** The colour or luminance range picker, while it's open (its sheet takes the rows' place). */
    var rangePicker by mutableStateOf<RangePicker?>(null)

    /** The pill under the top bar while a value's slider beside the mask part's bar is open ("Refine: +50"). */
    var barPill by mutableStateOf<String?>(null)

    /** An open tool of sliders (its gestures on the photo, its sliders under it), if any. */
    var paramTool by mutableStateOf<EditTool?>(null)

    /** The slider of [paramTool] picked (index in its params). */
    var paramIndex by mutableIntStateOf(0)

    /** A tool that opened one of the editor's own screens (crop, masks…), if any: ✕ and ✓ close it. */
    var legacyTool by mutableStateOf<EditTool?>(null)

    /** The bar's open tab: `favorites` (shown) or none. */
    var shellTab by mutableStateOf("favorites")

    /** Tools (all the tools by category) is open; the stack of edits is open. */
    var toolsSheet by mutableStateOf(false)
    var stackSheet by mutableStateOf(false)

    /** An open tool's own state (red eye's eyes, the point picked…). */
    var toolState by mutableStateOf<Any?>(null)

    /** Before and after side by side: on, where the line between them is (0..1 of the photo's width), the photo before. */
    var compare by mutableStateOf(false)
    var compareAt by mutableStateOf(0.5f)
    var beforeImage by mutableStateOf<ImageBitmap?>(null)

    /** The settings groups changed since import (the engine's `modified_groups`), for the stack. */
    var modifiedGroups by mutableStateOf<Set<String>>(emptySet())

    /** The masks' pictures in Masking's column: what each selects, white on black (by mask id). */
    var maskThumbs by mutableStateOf<Map<UInt, ImageBitmap>>(emptyMap())

    /** A luminance range's four lightnesses while the picker's slider moves them (before the engine has them back). */
    var liveStops by mutableStateOf<List<Double>?>(null)

    /** Where the history was as Masking opened: its Cancel takes back every step after it. */
    internal var maskingMark: ULong? = null

    /** Masking's Cancel is asking whether to discard its changes. */
    var discardMasking by mutableStateOf(false)

    /** There are steps since Masking opened (its Cancel would take them back). */
    var maskingEdited by mutableStateOf(false)

    /** Masking is a mode (its Cancel and Apply where the tools were): it has masks, or changes to discard. */
    val maskingMode: Boolean get() = tool == MainTool.MASKING && (masks.isNotEmpty() || maskingEdited)

    /** Values while a finger moves them (before the engine has them back): local sliders, a shape's numbers, a dragged shape. */
    var liveLocal by mutableStateOf<Map<String, Double>>(emptyMap())
    var liveShape by mutableStateOf<Map<String, Double>>(emptyMap())
    var liveShapeJson by mutableStateOf<String?>(null)

    /** The profile browser's sheet over the editor: `options` (its More) or `manage` (Manage Profiles), if open. */
    var profileSheet by mutableStateOf<String?>(null)

    /** The view shows the photo uncropped (the crop tool's): its frame is drawn over it. */
    var showingCropView by mutableStateOf(false)
    var presetTab by mutableStateOf("lightcraft")
    var mixerBand by mutableIntStateOf(0)
    var gradingRange by mutableStateOf("shadows")
    var lastPreset by mutableStateOf<PresetInfo?>(null)
    var presetAmount by mutableFloatStateOf(100f)
    var image by mutableStateOf<ImageBitmap?>(null)

    /** The GPU has drawn this photo into the view ([GpuView]): Compose's image of it is not drawn. */
    var onSurface by mutableStateOf(false)

    /**
     * Zoomed in, the part of the photo on screen rendered sharp, drawn over [image] (the reference's
     * foreground layer over its whole-photo one): only while it belongs to the [image] shown.
     */
    var detail by mutableStateOf<ViewDetail?>(null)
    var histogram by mutableStateOf<ImageHistogram?>(null)
    var showingBefore by mutableStateOf(false)

    /** View options' sheet is open over the editor. */
    var viewOptions by mutableStateOf(false)

    /** The photo's whole develop settings (JSON) as the editor opened it: Reset › To Open. */
    var openSettings: String? = null

    /** Info and rating's page is open over the editor (its More menu). */
    var infoPage by mutableStateOf(false)

    /** The preset options sheet (the top bar's More while Presets is open), Manage Presets, and the preset held. */
    var presetOptions by mutableStateOf(false)
    var managePresets by mutableStateOf(false)
    var presetHeld by mutableStateOf<PresetInfo?>(null)

    /** Versions' page is open over the editor (the undo card's). */
    var versionsPage by mutableStateOf(false)

    /** Copy Settings' page of settings groups is open over the editor (its More menu). */
    var copyPicker by mutableStateOf(false)

    /** Organize's album list is open over the editor (its More menu). */
    var organize by mutableStateOf(false)

    /** The photo alone on the screen (a tap on it): no bars, panel or rows, the system's bars hidden. */
    var immersive by mutableStateOf(false)
    var history by mutableStateOf(EditHistory(null, null))
    var exporting by mutableStateOf(false)
    var rendering by mutableStateOf(false)
    internal var viewport = IntSize.Zero
    internal var zoom = 1f

    /** How far the zoomed photo is moved from the middle of the view (px). */
    internal var pan = Offset.Zero

    /** The view has the photo's own render (not a stand-in). */
    internal var rendered = false

    /** When the photo was opened, and how long its first full-quality view took (ms), for the render timings. */
    internal var openedAt = 0L
    var openMs by mutableStateOf<Long?>(null)

    /** The control being dragged: an engine interaction is open for it (one undo step). */
    internal var adjusting: String? = null

    /** The crop a straighten gesture started from (rect, angle): every move works from it (issue 8). */
    internal var straightenFrom: Pair<DoubleArray, Double>? = null

    fun control(id: String): DevelopControl? = controls.firstOrNull { it.id == id }
}

/**
 * [image]: the `window` (in pixels of the zoomed frame) of the view as it would look rendered whole
 * at `frame` (the photo fitted to that size), sharp where the whole-photo render [base] is
 * magnified.
 */
class ViewDetail(val image: ImageBitmap, val frame: IntSize, val window: IntRect, val base: ImageBitmap)

private fun IntRect.covers(r: IntRect) = r.left >= left && r.top >= top && r.right <= right && r.bottom <= bottom

/** Rendered images by key, at most [bytes] of them (grid thumbnails, preset and profile looks). */
class BitmapCache(bytes: Int) {
    private val cache = object : LruCache<String, ImageBitmap>(bytes) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun peek(key: String): ImageBitmap? = cache.get(key)

    suspend fun load(key: String, render: suspend () -> ImageBitmap?): ImageBitmap? = peek(key) ?: render()?.also { cache.put(key, it) }

    fun clear() = cache.evictAll()
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val lightcraft = app as LightcraftApplication

    var engine by mutableStateOf<Engine?>(null)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var photos by mutableStateOf<List<PhotoInfo>>(emptyList())
        private set
    var importing by mutableStateOf(false)
        private set
    var editor by mutableStateOf<EditorState?>(null)
        private set
    var presets by mutableStateOf<List<PresetInfo>>(emptyList())
        private set
    var profiles by mutableStateOf<List<ProfileEntry>>(emptyList())
        private set
    val wbModes: List<Choice> = runCatching { whiteBalanceModes() }.getOrDefault(emptyList())

    private val prefs = app.getSharedPreferences("library", Application.MODE_PRIVATE)

    /** What the grid shows (the title's menu). */
    var view by mutableStateOf(LibraryView.ALL)
        private set

    /** The filter sheet's choices and the search words. */
    var filter by mutableStateOf(LibraryFilter())
        private set

    /** A search is being typed (its sent words are the filter's; the Gallery tab has no search). */
    var searching by mutableStateOf(false)

    /** The sort sheet's key (as the engine names it) and direction. */
    var sortKey by mutableStateOf("captureDate")
        private set
    var newestFirst by mutableStateOf(true)
        private set

    /** View options, kept between launches: a justified or a square grid, and its segments. */
    var justified by mutableStateOf(prefs.getBoolean("justified", true))
        private set
    var segmentBy by mutableStateOf(prefs.getString("segmentBy", "none") ?: "none")
        private set

    /** The profiles starred as favourites (by id), kept between launches: the reference's Favorites group. */
    var favoriteProfiles by mutableStateOf(prefs.getStringSet("favoriteProfiles", null)?.toSet() ?: setOf("lc.color", "lc.mono"))
        private set

    fun toggleFavoriteProfile(id: String) {
        val next = if (id in favoriteProfiles) favoriteProfiles - id else favoriteProfiles + id
        favoriteProfiles = next
        prefs.edit().putStringSet("favoriteProfiles", next).apply()
    }

    /** What the editor shows over the photo (its View options): `none`, `info` (where the photo is, its name and date) or `histogram`, kept between launches. */
    var viewOverlay by mutableStateOf(prefs.getString("viewOverlay", "none") ?: "none")
        private set

    fun showOverlay(overlay: String) {
        viewOverlay = overlay
        prefs.edit().putString("viewOverlay", overlay).apply()
    }

    /** The clipping warnings over the photo (burnt highlights red, blocked shadows blue), kept between launches. */
    var clipWarnings by mutableStateOf(prefs.getBoolean("clipWarnings", false))
        private set

    fun toggleClipWarnings() {
        clipWarnings = !clipWarnings
        prefs.edit().putBoolean("clipWarnings", clipWarnings).apply()
        requestView()
    }

    /** Before and after side by side, a line to move between them; the photo before is rendered once at the view's size. */
    fun toggleCompare() {
        val ed = editor ?: return
        ed.compare = !ed.compare
        if (ed.compare) {
            refreshBefore(ed)
        } else {
            ed.beforeImage = null
            val e = engine ?: return
            viewModelScope.launch { withContext(e.viewRenders) { runCatching { e.session.clearCompare() } } }
        }
    }

    /**
     * The "before" of the comparison: the photo without its edits, framed exactly as the edited one
     * (crop, straightening, lens, canvas), at the view's size. Kept on the GPU beside the view when
     * the GPU draws it, else as a bitmap.
     */
    internal fun refreshBefore(ed: EditorState) {
        val e = engine ?: return
        val vp = ed.viewport
        if (vp.width <= 0 || vp.height <= 0) return
        viewModelScope.launch {
            val onGpu = surfaceReady && withContext(e.viewRenders) {
                runCatching { e.session.presentCompareBefore(ed.photoId, vp.width.toUInt(), vp.height.toUInt()) }.getOrDefault(false)
            }
            if (onGpu) {
                if (ed.compare) ed.beforeImage = null
                return@launch
            }
            val before = withContext(e.viewRenders) { runCatching { e.session.renderCompareBefore(ed.photoId, vp.width.toUInt(), vp.height.toUInt()).toImageBitmap() }.getOrNull() }
            if (ed.compare) ed.beforeImage = before
        }
    }

    /** Which profiles the browser shows (its More sheet): `all`, `color` or `bw`, kept between launches. */
    var profileFilter by mutableStateOf(prefs.getString("profileFilter", "all") ?: "all")
        private set

    fun filterProfiles(filter: String) {
        profileFilter = filter
        prefs.edit().putString("profileFilter", filter).apply()
    }

    /** The profile groups Manage Profiles hides from the browser, kept between launches. */
    var hiddenProfileGroups by mutableStateOf(prefs.getStringSet("hiddenProfileGroups", null)?.toSet() ?: emptySet())
        private set

    /** Preset groups hidden by Manage Presets, kept between launches. */
    var hiddenPresetGroups by mutableStateOf(prefs.getStringSet("hiddenPresetGroups", null)?.toSet() ?: emptySet())
        private set

    fun hidePresetGroups(groups: Set<String>) {
        hiddenPresetGroups = groups
        prefs.edit().putStringSet("hiddenPresetGroups", groups).apply()
    }

    fun hideProfileGroups(groups: Set<String>) {
        hiddenProfileGroups = groups
        prefs.edit().putStringSet("hiddenProfileGroups", groups).apply()
    }

    /** How large the grid's photos are: one of [GRID_SIZES] (pinched in or out a step at a time), kept between launches. */
    var gridSize by mutableIntStateOf(prefs.getInt("gridSize", 2).coerceIn(0, GRID_SIZES.lastIndex))
        private set

    fun stepGridSize(by: Int) {
        val next = (gridSize + by).coerceIn(0, GRID_SIZES.lastIndex)
        if (next == gridSize) return
        gridSize = next
        prefs.edit().putInt("gridSize", next).apply()
    }

    /** Ratings, flags and the edited mark on the grid's cells: off, clean cells, as the reference app (it has no switch for them). */
    val showBadges = false

    /** What Save a copy and Share write (the export sheet's choices). */
    var exportChoice by mutableStateOf(loadExportChoice())
        private set

    private fun loadExportChoice(): ExportChoice =
        // (an Original remembered by an earlier version starts from the default file type instead, see export)
        ExportChoice.fromPrefs(prefs.getString("export", null)).let { if (it.format == "original") it.copy(format = ExportChoice().format) else it }

    /** [ed]'s photo exported small as [choice] asks (its watermark, say), for a preview (null: it failed). */
    suspend fun exportPreview(ed: EditorState, choice: ExportChoice): ImageBitmap? {
        val e = engine ?: return null
        val options = JSONObject(choice.copy(format = "jpeg", dimensions = "custom", customEdge = 1200, quality = 85).json()).toString()
        return runCatching {
            val file = withContext(e.viewRenders) { e.session.export(ed.photoId, options) }
            withContext(Dispatchers.Default) { android.graphics.BitmapFactory.decodeByteArray(file.bytes, 0, file.bytes.size)?.asImageBitmap() }
        }.getOrNull()
    }

    /** The export presets: LightCraft's and yours (`export.presets`): name, built in, and their `app.export` params. */
    suspend fun exportPresets(): List<Triple<String, Boolean, JSONObject>> {
        val e = engine ?: return emptyList()
        return runCatching {
            val a = JSONArray(e.command { execute("export.presets", "{}") })
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i) }.map { Triple(it.optString("name"), it.optBoolean("builtin"), it.optJSONObject("params") ?: JSONObject()) }
        }.getOrDefault(emptyList())
    }

    /** Save the export page's settings as preset [name] (one of yours of that name is replaced). */
    fun saveExportPreset(name: String, choice: ExportChoice, done: () -> Unit) {
        val e = engine ?: return
        if (name.isBlank()) return
        viewModelScope.launch {
            runCatching { e.command { execute("export.savePreset", JSONObject().put("name", name.trim()).put("params", JSONObject(choice.json())).toString()) } }
                .onSuccess {
                    say(tr(R.string.msg_preset_saved, name.trim()))
                    done()
                }
                .onFailure { say(it.message) }
        }
    }

    fun deleteExportPreset(name: String, done: () -> Unit) {
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("export.deletePreset", JSONObject().put("name", name).toString()) } }
                .onSuccess { done() }
                .onFailure { say(it.message) }
        }
    }

    /** A watermark graphic from the phone, copied into the app's files; [done] gets its path. */
    fun stageWatermark(uri: Uri, done: (String) -> Unit) {
        viewModelScope.launch {
            val dir = File(getApplication<Application>().filesDir, "watermarks")
            val file = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), listOf(uri), dir).firstOrNull() }
            if (file == null) say(tr(R.string.that_picture_couldn_t_be_read)) else done(file.absolutePath)
        }
    }

    /** Counts of the library's views, the albums and what the filter can pick from. */
    var overview by mutableStateOf<LibraryOverview?>(null)
        private set

    /** The home screen's tab: `device` (the phone's gallery) or `library` (LightCraft's), kept between launches. */
    var homeTab by mutableStateOf(prefs.getString("homeTab", "library") ?: "library")
        private set

    /** What the Device tab may see of the gallery, its photos, and the album (folder) it shows (null: all). */
    var deviceAccess by mutableStateOf(DeviceAccess.NONE)
        private set
    var devicePhotos by mutableStateOf<List<DevicePhoto>>(emptyList())
        private set
    var deviceAlbum by mutableStateOf<String?>(null)
        private set

    /** The Gallery tab's kinds of photo shown (`jpg`: JPEGs, PNGs and the like; `raw`): both at first, and again each launch. */
    var deviceKinds by mutableStateOf(deviceKindsAll)
        private set

    /** The Gallery tab's order by the date taken: oldest first, else newest first (kept between launches). */
    var deviceAscending by mutableStateOf(prefs.getBoolean("deviceAscending", false))
        private set

    /** The Gallery tab's headings: `none`, `year`, `month`, `day` (at first) or `hour` (kept between launches). */
    var deviceSegment by mutableStateOf(prefs.getString("deviceSegment", "day")?.takeIf { u -> segmentUnits.any { it.first == u } } ?: "day")
        private set

    /** How large the Gallery tab's photos are (pinched, as the library's grid), kept between launches. */
    var deviceGridSize by mutableIntStateOf(prefs.getInt("deviceGridSize", 2).coerceIn(0, GRID_SIZES.lastIndex))
        private set

    /** A kind of photo is left out. */
    val deviceFiltered: Boolean get() = deviceKinds != deviceKindsAll

    private val shownDevice = derivedStateOf {
        val inAlbum = deviceAlbum?.let { a -> devicePhotos.filter { it.album == a } } ?: devicePhotos
        val kinds = deviceKinds
        val shown = if (kinds == deviceKindsAll) inAlbum else inAlbum.filter { deviceKind(it) in kinds }
        if (deviceAscending) shown.asReversed() else shown
    }

    /** The Gallery tab's photos: its folder's, of the kinds shown, by the date taken. */
    val shownDevicePhotos: List<DevicePhoto> get() = shownDevice.value

    /** Show or leave out a kind of photo ([deviceKindsAll]); the last one shown stays. */
    fun toggleDeviceKind(kind: String) {
        val next = if (kind in deviceKinds) deviceKinds - kind else deviceKinds + kind
        if (next.isNotEmpty()) deviceKinds = next
    }

    fun clearDeviceFilter() {
        deviceKinds = deviceKindsAll
    }

    fun toggleDeviceOrder() {
        deviceAscending = !deviceAscending
        prefs.edit().putBoolean("deviceAscending", deviceAscending).apply()
    }

    fun setDeviceSegments(unit: String) {
        deviceSegment = unit
        prefs.edit().putString("deviceSegment", unit).apply()
    }

    fun stepDeviceGridSize(by: Int) {
        val next = (deviceGridSize + by).coerceIn(0, GRID_SIZES.lastIndex)
        if (next == deviceGridSize) return
        deviceGridSize = next
        prefs.edit().putInt("deviceGridSize", next).apply()
    }

    /** The gallery's thumbnails. */
    private val deviceThumbs = BitmapCache(32 shl 20)

    /** Select mode (batch edit): the photos picked, by id. */
    var selecting by mutableStateOf(false)
        private set
    var selected by mutableStateOf<Set<ULong>>(emptySet())
        private set

    /** Photos (and looks, and sizes) already prepared for the editor. */
    private val prefetched = HashSet<String>()

    /** Grid thumbnails by photo and look (an edit is a new key). */
    val thumbnails = BitmapCache(48 shl 20)

    /** Preset and profile previews of the edited photo. */
    private val looks = BitmapCache(32 shl 20)
    val messages = Channel<UiMessage>(Channel.BUFFERED)

    private data class ViewRequest(val photo: ULong, val width: Int, val height: Int, val draft: Boolean, val before: Boolean, val crop: Boolean, val mask: MaskOverlay?, val seq: Long, val tag: String? = null)

    /** The part of the zoomed view to render sharp over [base] (see [ViewDetail]). */
    private class DetailRequest(val photo: ULong, val frame: IntSize, val window: IntRect, val before: Boolean, val mask: MaskOverlay?, val base: ImageBitmap)

    /** The bitmaps slider drags' drafts are drawn into, used again from one draft to the next. */
    private val draftBitmaps = DraftBitmaps()

    /**
     * The draft budget (pixels), adapted to this phone: after each draft, smaller when it took longer than
     * [DRAFT_TARGET_MS], larger when it took well under, so a drag stays at 60 frames a second at the
     * sharpest draft the phone affords.
     */
    private var draftPixels = DRAFT_PIXELS

    /** When the drafts of the last second were shown (ms, elapsed realtime), for the frame rate. */
    private val draftTimes = ArrayDeque<Long>()

    /** Show the editor's render timings over the photo (Preferences), kept between launches. */
    var showRenderStats by mutableStateOf(prefs.getBoolean("renderStats", false))
        private set

    /** The last render's timings, and the renderer (GPU and its adapter, or CPU and why). */
    var renderStats by mutableStateOf<RenderStats?>(null)
        private set
    var renderBackend by mutableStateOf<String?>(null)
        private set

    /** The red eye tool's diagnostic view (Preferences): each mask's outline, its search circle, the redness. */
    var showRedEyeDiagnostic by mutableStateOf(prefs.getBoolean("redEyeDiagnostic", false))
        private set

    fun setRedEyeDiagnostic(on: Boolean) {
        showRedEyeDiagnostic = on
        prefs.edit().putBoolean("redEyeDiagnostic", on).apply()
    }

    fun setRenderStats(on: Boolean) {
        showRenderStats = on
        prefs.edit().putBoolean("renderStats", on).apply()
        if (on) refreshBackend()
    }

    /** Which renderer the last view used: the GPU (its adapter) or the CPU (why). */
    private fun refreshBackend() {
        val e = engine ?: return
        viewModelScope.launch {
            val gpu = runCatching { JSONObject(e.command { execute("app.gpu", "") }) }.getOrNull() ?: return@launch
            val text = { k: String -> gpu.optString(k).takeIf { it.isNotBlank() && it != "null" } }
            val fallback = text("lastFallback")
            renderBackend = when {
                gpu.optBoolean("available") && gpu.optBoolean("enabled", true) && fallback == null -> tr(R.string.stats_gpu, text("adapter") ?: "Vulkan")
                else -> tr(R.string.stats_cpu, fallback ?: text("reason") ?: tr(R.string.about_no_gpu))
            }
            chipUse = withContext(Dispatchers.IO) { runCatching { e.session.chipUse() }.getOrNull() }
        }
    }

    /** Which chip renders, draws the view and runs the AI (Preferences › render timings). */
    var chipUse by mutableStateOf<ChipUse?>(null)
        private set

    // ---- The GPU view: the engine's GPU draws the photo straight into [GpuView]'s window ----

    /**
     * How the editor's photo reaches the screen (Preferences › Preview display): `gpu`, the GPU draws it
     * into its own surface ([GpuView]); `compat`, as bitmaps Compose draws, with the adaptive draft.
     */
    var previewMode by mutableStateOf(prefs.getString("previewMode", "gpu") ?: "gpu")
        private set

    /** Why GPU direct was given up for this run (no picture reached the screen): the view is then drawn as in Compatibility. */
    var previewFallback by mutableStateOf<String?>(null)
        private set

    /** The editor's view is drawn by the GPU into [GpuView] (else as bitmaps). */
    val gpuPreview: Boolean get() = previewMode == "gpu" && previewFallback == null

    fun choosePreviewMode(mode: String) {
        previewMode = mode
        // choosing GPU direct again tries it again
        previewFallback = null
        missedFrames = 0
        prefs.edit().putString("previewMode", mode).apply()
        if (mode != "gpu") {
            surfaceReady = false
            editor?.onSurface = false
        }
        requestView()
    }

    /** Pictures put on screen: by the GPU since its surface came, or bitmaps shown. */
    private var framesShown = 0L
    private var bitmapsShown = 0L

    /** The slider and value of the latest change, given to the requests for pictures (render timings). */
    private var viewTag: String? = null

    /** The last request whose picture reached the screen (either way), and the pictures the GPU could not show in a row. */
    private var lastShownSeq = -1L
    private var missedFrames = 0

    /** When the render under way started (elapsed ms; null: none), so a slow render is not taken for a stuck screen. */
    private var renderingSince: Long? = null

    /** The last frame's work on the render thread (its render and present), ns. */
    private var frameNanos = 0L
    private var presentDeadline: Job? = null

    /**
     * Into the GPU's surface, the picture asked for as request [seq] must be on screen within
     * [PRESENT_DEADLINE_MS]; if not (and no render is merely slow), the view goes to Compatibility.
     */
    private fun armPresentDeadline(seq: Long) {
        if (!surfaceReady || !gpuPreview || presentDeadline?.isActive == true) return
        presentDeadline = viewModelScope.launch {
            delay(PRESENT_DEADLINE_MS)
            while (surfaceReady && gpuPreview && lastShownSeq < seq) {
                val since = renderingSince
                val now = android.os.SystemClock.elapsedRealtime()
                // a render still under way (a first open, a big raw): its picture is coming, up to 3 deadlines
                if (since != null && now - since < PRESENT_DEADLINE_MS * 3) {
                    delay(100)
                    continue
                }
                fallBackToCompat(tr(R.string.preview_no_frame))
                break
            }
        }
    }

    /** GPU direct showed nothing: the view is drawn as bitmaps from now on (this run), and the render timings say why. */
    private fun fallBackToCompat(reason: String) {
        if (previewFallback != null) return
        previewFallback = reason
        android.util.Log.w("LightCraft", "view: Compatibility from now on ($reason)")
        // (GpuView leaves the editor, its surface is detached)
        surfaceReady = false
        editor?.onSurface = false
        lastRenderedSeq = -1
        requestView()
    }

    /** The GPU drew [req]'s picture but could not put it on screen ([failure]): shown as a bitmap instead; three in a row, Compatibility. */
    private fun noteMissedFrame(failure: String?) {
        android.util.Log.w("LightCraft", "view: a picture missed the screen (${failure ?: "?"})")
        if (++missedFrames >= PRESENT_FAILURES_MAX) fallBackToCompat(failure ?: tr(R.string.preview_no_frame))
    }

    /** Views are drawn into the GPU's surface (false: into bitmaps Compose draws). Main thread. */
    private var surfaceReady = false

    /** Counts attaches and detaches, so an attach that finishes after its surface went away lets it go. */
    private var surfaceGen = 0

    /** The last draft was drawn on the GPU from start to screen (its budget may then grow to the view's size). */
    private var draftOnGpu = false

    /** The last request rendered (a request may come round again after a frame's wait). */
    private var lastRenderedSeq = -1L

    /** Where the photo sits in the view (zoom, move, swipe, comparison line): the latest wins, drawn once per frame. */
    private val viewTransforms = MutableStateFlow<ViewTransform?>(null)

    /** [GpuView]'s surface is there ([surface]'s window, [width] × [height] px): draw into it from now on. */
    fun attachViewSurface(surface: Surface, width: Int, height: Int) {
        val e = engine ?: return
        if (!gpuPreview) return
        val handle = runCatching { NativeSurface.attach(surface) }.getOrDefault(0L)
        if (handle == 0L) return
        val gen = ++surfaceGen
        viewModelScope.launch {
            // (the device may still be starting: views go on as bitmaps meanwhile)
            val attached = withContext(Dispatchers.IO) { runCatching { e.session.attachViewSurface(handle, width.toUInt(), height.toUInt()) } }
            if (gen != surfaceGen) {
                // gone while it was being attached
                withContext(Dispatchers.IO) { runCatching { e.session.detachViewSurface() } }
                return@launch
            }
            attached
                .onSuccess {
                    if (!gpuPreview) {
                        withContext(Dispatchers.IO) { runCatching { e.session.detachViewSurface() } }
                        return@onSuccess
                    }
                    surfaceReady = true
                    missedFrames = 0
                    viewTransforms.value?.let { t -> withContext(e.viewRenders) { runCatching { e.session.setViewTransform(t) } } }
                    requestView()
                    editor?.let { if (it.compare) refreshBefore(it) }
                }
                .onFailure { android.util.Log.w("LightCraft", "view: drawn as bitmaps (${it.message})") }
            if (showRenderStats) refreshBackend()
        }
    }

    fun resizeViewSurface(width: Int, height: Int) {
        val e = engine ?: return
        viewModelScope.launch(Dispatchers.IO) { runCatching { e.session.resizeViewSurface(width.toUInt(), height.toUInt()) } }
    }

    /** [GpuView]'s surface is going: returns once nothing draws into it (the photo goes back to a bitmap). */
    fun detachViewSurface() {
        surfaceGen++
        surfaceReady = false
        editor?.onSurface = false
        val e = engine ?: return
        runCatching { e.session.detachViewSurface() }
    }

    /** Where the photo sits in the view (from [PhotoView], as the finger moves). */
    fun setViewTransform(t: ViewTransform) {
        viewTransforms.value = t
    }

    /** The screen's next frame (Choreographer): a render or a redraw starts then, with the latest values. */
    private suspend fun awaitVsync(e: Engine): Long = withContext(e.viewRenders) {
        // (the render thread's own Choreographer: the frame's start comes there, the main thread is not involved)
        val choreographer = Choreographer.getInstance()
        suspendCancellableCoroutine { c ->
            val callback = Choreographer.FrameCallback { c.resume(it) }
            choreographer.postFrameCallback(callback)
            c.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
        }
    }

    /** Zoom, move, swipe: the pictures already on the GPU drawn again, once per frame, never rendered. */
    private suspend fun redrawViews(e: Engine) {
        viewTransforms.filterNotNull().collect {
            if (surfaceReady) awaitVsync(e)
            val t = viewTransforms.value ?: return@collect
            val ready = surfaceReady
            withContext(e.viewRenders) {
                runCatching {
                    e.session.setViewTransform(t)
                    if (ready) e.session.redrawView()
                }
            }
        }
    }

    /**
     * [req] rendered by the GPU and drawn straight into the view (no pixels back to the CPU during a
     * drag). False: no surface (the bitmap path renders it).
     */
    private suspend fun presentView(e: Engine, ed: EditorState, req: ViewRequest): Boolean {
        ed.rendering = true
        val shown = withContext(e.viewRenders) {
            runCatching { e.session.presentView(req.photo, req.width.toUInt(), req.height.toUInt(), req.draft, req.before, req.mask) }
        }
        val pv = shown.getOrNull()
        if (pv == null || !pv.presented) {
            // (no surface, or the picture could not be put on screen: the bitmap path shows it, never a
            // frozen picture; a GPU that keeps failing is given up)
            if (pv != null && editor === ed) noteMissedFrame(pv.failure)
            ed.rendering = false
            return false
        }
        if (editor !== ed) return true
        missedFrames = 0
        framesShown = pv.framesPresented.toLong()
        lastShownSeq = req.seq
        ed.onSurface = true
        // (a draft drawn by the GPU reads nothing back: the histogram stays the last full render's until the release)
        if (!(req.draft && pv.direct)) ed.histogram = pv.histogram
        ed.rendered = true
        ed.showingCropView = false
        // a sharp window belongs to the picture it was cut from
        if (ed.detail != null) ed.detail = null
        noteRender(ed, req, pv.width.toInt(), pv.height.toInt(), pv.engineMs, pv.uploadMs + pv.presentMs, pv)
        takePendingCrop(ed, req.seq)
        if (!req.draft && !req.before && viewRequests.value?.seq == req.seq) {
            // the pixels on screen, read back once the drag is over, for what reads the photo
            // (zoom bounds, the sharp windows, the tools that look at it)
            val snap = withContext(e.viewRenders) { runCatching { e.session.snapshotView()?.toImageBitmap() }.getOrNull() }
            if (snap != null && editor === ed && viewRequests.value?.seq == req.seq) {
                ed.image = snap
                requestDetail()
            }
            if (ed.adjusting == null) {
                prepareFaces(e, ed)
                prefetchNeighbours(e, ed, req.width, req.height)
            }
            // (a new crop or straightening frames the "before" anew)
            if (ed.compare) refreshBefore(ed)
        }
        ed.rendering = false
        return true
    }

    /** What runs where (render timings): the main thread, the render thread, the compute pool, the efficient cores, ADPF, the heat. */
    private fun chipLines(): List<String> {
        val chip = engine?.chip ?: return emptyList()
        val roles = chip.roles
        val core = { tid: Int -> chip.lastCore(tid).takeIf { it >= 0 }?.toString() ?: "?" }
        val heat = when (chip.thermalStatus) {
            android.os.PowerManager.THERMAL_STATUS_NONE -> R.string.heat_none
            android.os.PowerManager.THERMAL_STATUS_LIGHT -> R.string.heat_light
            android.os.PowerManager.THERMAL_STATUS_MODERATE -> R.string.heat_moderate
            android.os.PowerManager.THERMAL_STATUS_SEVERE -> R.string.heat_severe
            else -> R.string.heat_critical
        }
        val room = chip.thermalHeadroom()
        val adpf = when (chip.hintState) {
            "on" -> R.string.adpf_on
            "refused" -> R.string.adpf_refused
            "unsupported" -> R.string.adpf_unsupported
            "…" -> R.string.adpf_waiting
            else -> R.string.adpf_old
        }
        return listOf(
            tr(R.string.stats_role_ui, core(android.os.Process.myPid())),
            tr(R.string.stats_role_render, core(chip.renderTid), "%.1f".format(frameNanos / 1e6)),
            tr(R.string.stats_role_compute, "${roles?.computeThreads?.size ?: 0}", ChipWork.cores(roles?.performance ?: emptyList())),
            tr(R.string.stats_role_small, ChipWork.cores(roles?.efficiency ?: emptyList()), chip.efficientTids().joinToString(",") { core(it) }.ifEmpty { "—" }),
            tr(R.string.stats_role_adpf, tr(adpf), "${chip.hintThreads}"),
            tr(R.string.stats_role_heat, tr(heat), if (room.isNaN()) "—" else "%.2f".format(room), "%.2f".format(chip.draftFactor())),
        )
    }

    /** Note [req]'s timings: the frame rate, the draft budget for the next draft, the open time, the log. */
    private fun noteRender(ed: EditorState, req: ViewRequest, width: Int, height: Int, engineMs: Float, bitmapMs: Float, shown: PresentedView? = null) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (req.draft) {
            draftTimes.addLast(now)
            // drawn by the GPU, the draft only has the engine's time (and an upload) to fit in a frame
            draftOnGpu = shown?.direct == true
            val target = if (draftOnGpu) DRAFT_TARGET_GPU_MS else DRAFT_TARGET_MS
            val took = if (shown != null) shown.engineMs + shown.uploadMs else engineMs + bitmapMs
            draftPixels = when {
                took > target * 1.15f -> draftPixels * 0.85f
                took < target * 0.6f -> draftPixels * 1.1f
                else -> draftPixels
            }.coerceIn(DRAFT_PIXELS_MIN, if (draftOnGpu) DRAFT_PIXELS_MAX_GPU else DRAFT_PIXELS_MAX)
        } else if (ed.openMs == null && !req.before && !req.crop) {
            ed.openMs = now - ed.openedAt
        }
        while (draftTimes.isNotEmpty() && now - draftTimes.first() > 1000) draftTimes.removeFirst()
        if (!showRenderStats) return
        val stats = RenderStats(
            req.draft, width, height, engineMs, bitmapMs, draftTimes.size, draftPixels.toInt(), shown?.uploadMs, shown?.presentMs, shown?.direct == true,
            if (shown != null) framesShown else bitmapsShown, req.tag, chipLines(),
        )
        renderStats = stats
        if (!req.draft) refreshBackend()
        android.util.Log.i(
            "LightCraftPerf",
            "${if (req.draft) "draft" else "full"} ${width}x$height engine ${"%.1f".format(engineMs)} ms " +
                (if (shown != null) "upload ${"%.1f".format(shown.uploadMs)} ms present ${"%.1f".format(shown.presentMs)} ms direct ${shown.direct}" else "bitmap ${"%.1f".format(bitmapMs)} ms") +
                " fps ${stats.fps} budget ${stats.draftBudget} shown ${stats.framesShown}",
        )
    }

    /** The latest view the editor wants: a busy render loop skips straight to the newest. */
    private val viewRequests = MutableStateFlow<ViewRequest?>(null)
    private var requestSeq = 0L

    /** The latest sharp part a zoomed view wants (null: none). */
    private val detailRequests = MutableStateFlow<DetailRequest?>(null)

    init {
        viewModelScope.launch {
            lightcraft.engine.await()
                .onSuccess { e ->
                    engine = e
                    e.problem?.let { say(tr(R.string.msg_library_demo, it)) }
                    // the order the library was left in (the engine keeps it with the library)
                    runCatching { JSONObject(e.command { execute("library.state", "") }).optJSONObject("sort") }.getOrNull()?.let {
                        newestFirst = !it.optBoolean("ascending", false)
                        sortKey = it.optString("key", "captureDate").takeIf { k -> sortKeys.any { (id, _) -> id == k } } ?: "captureDate"
                    }
                    refreshPhotos()
                    runCatching { e.command { presets() to profiles() } }.onSuccess { (pr, pf) ->
                        presets = pr
                        profiles = pf
                    }
                    launch { renderDetails(e) }
                    launch { redrawViews(e) }
                    renderViews(e)
                }
                .onFailure { loadError = it.message ?: it.toString() }
        }
    }

    private fun say(text: String?, actionLabel: String? = null, action: (() -> Unit)? = null) {
        messages.trySend(UiMessage(text ?: tr(R.string.something_went_wrong), actionLabel, action))
    }

    /**
     * [text] with an Undo for the step whose mark is [depth] (`historyDepth()` right after it): it
     * takes back that step, never a later one.
     */
    private fun sayUndoable(text: String, depth: ULong) {
        val e = engine ?: return
        say(text, tr(R.string.undo)) {
            viewModelScope.launch {
                val undone = runCatching { e.command { undoAt(depth) } }.getOrDefault(false)
                if (!undone) say(tr(R.string.can_t_undo_that_now_other_changes_came_after_it))
                refreshPhotos()
            }
        }
    }

    private suspend fun refreshPhotos() {
        val e = engine ?: return
        runCatching { e.command { photos() to libraryOverview() } }.onSuccess { (p, o) ->
            photos = p
            overview = o
            // photos that left the view leave the selection
            if (selected.isNotEmpty()) selected = selected.intersect(p.map { it.id }.toSet())
        }
    }

    /** The size [ed]'s photo exports at with [choice], its crop and size applied (null: unknown). */
    suspend fun exportSize(ed: EditorState, choice: ExportChoice): ImageSize? {
        val e = engine ?: return null
        return runCatching { e.command { exportSize(ed.photoId, choice.json()) } }.getOrNull()
    }

    /** A photo by id (an album's cover, say), when the library has it. */
    suspend fun photoInfo(id: ULong): PhotoInfo? {
        val e = engine ?: return null
        return runCatching { e.command { photo(id) } }.getOrNull()
    }

    fun thumbnailKey(p: PhotoInfo) = "${p.id}:${p.settingsHash}"

    suspend fun thumbnail(photo: PhotoInfo): ImageBitmap? {
        val e = engine ?: return null
        return thumbnails.load(thumbnailKey(photo)) {
            withContext(e.thumbnails) {
                runCatching { e.session.renderThumbnail(photo.id, THUMB_EDGE.toUInt()).toImageBitmap() }.getOrNull()
            }
        }
    }

    fun presetKey(p: PhotoInfo, preset: String) = "preset:${p.id}:${p.settingsHash}:$preset"

    fun profileKey(p: PhotoInfo, profile: String) = "profile:${p.id}:${p.settingsHash}:$profile"

    fun peekLook(key: String): ImageBitmap? = looks.peek(key)

    /** The edited photo with preset [preset] applied, as the preset browser shows it. */
    suspend fun presetPreview(photo: PhotoInfo, preset: String): ImageBitmap? {
        val e = engine ?: return null
        return looks.load(presetKey(photo, preset)) {
            withContext(e.looks) {
                runCatching { e.session.renderPresetThumbnail(photo.id, preset, LOOK_EDGE.toUInt()).toImageBitmap() }.getOrNull()
            }
        }
    }

    /** The edited photo with profile [profile] instead of its own. */
    suspend fun profilePreview(photo: PhotoInfo, profile: String): ImageBitmap? {
        val e = engine ?: return null
        return looks.load(profileKey(photo, profile)) {
            withContext(e.looks) {
                runCatching { e.session.renderProfileThumbnail(photo.id, profile, LOOK_EDGE.toUInt()).toImageBitmap() }.getOrNull()
            }
        }
    }

    // ------------------------------------------------------------------ library

    /** Import picked or shared documents: copied next to the library, then moved into it. */
    fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        importFiles { e -> PhotoFiles.stage(getApplication(), uris, e.stagingDir) }
    }

    /**
     * Profiles picked from the phone's files (`.cube` looks, `.dcp` camera profiles, or zips of them): copied into the
     * library's profiles (the engine's `profile.import`), each in its group, then listed.
     */
    fun importProfiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            val dir = File(getApplication<Application>().cacheDir, "profile-import")
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), uris, dir) }
                if (files.isEmpty()) error(tr(R.string.the_selected_files_couldn_t_be_read))
                try {
                    JSONObject(e.command { execute("profile.import", JSONObject().put("paths", JSONArray(files.map { it.absolutePath })).toString()) })
                } finally {
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            result.onSuccess { r ->
                runCatching { e.command { profiles() } }.onSuccess { profiles = it }
                val done = r.optJSONArray("imported")?.length() ?: 0
                val failed = r.optJSONArray("failed")?.length() ?: 0
                say(
                    when {
                        done == 0 -> tr(R.string.no_profiles_imported_the_files_aren_t_cube_looks)
                        failed > 0 -> tr(R.string.msg_imported_some_unread, trn(R.plurals.n_profiles, done, done), "$failed")
                        else -> tr(R.string.msg_imported_items, trn(R.plurals.n_profiles, done, done))
                    },
                )
            }.onFailure { say(tr(R.string.msg_import_failed, it.message.orEmpty())) }
        }
    }

    /** Import Presets: preset files (and zips and folders of them) staged and read in, in their own groups. */
    fun importPresets(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            val dir = File(getApplication<Application>().cacheDir, "preset-import")
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), uris, dir) }
                if (files.isEmpty()) error(tr(R.string.the_selected_files_couldn_t_be_read))
                try {
                    JSONObject(e.command { execute("preset.import", JSONObject().put("paths", JSONArray(files.map { it.absolutePath })).toString()) })
                } finally {
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            result.onSuccess { r ->
                runCatching { e.command { presets() } }.onSuccess { presets = it }
                val done = r.optJSONArray("imported")?.length() ?: 0
                val failed = r.optJSONArray("failed")?.length() ?: 0
                say(
                    when {
                        done == 0 -> tr(R.string.no_presets_imported_the_files_aren_t_presets)
                        failed > 0 -> tr(R.string.msg_imported_some_unread, trn(R.plurals.n_presets, done, done), "$failed")
                        else -> tr(R.string.msg_imported_items, trn(R.plurals.n_presets, done, done))
                    },
                )
            }.onFailure { say(tr(R.string.msg_import_failed, it.message.orEmpty())) }
        }
    }

    /** A preset command (`preset.update`, `.rename`, `.move`, `.delete`), then the presets read again. */
    private fun presetCommand(command: String, params: JSONObject, done: String? = null) {
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute(command, params.toString()); presets() } }
                .onSuccess {
                    presets = it
                    done?.let { text -> say(text) }
                }
                .onFailure { say(it.message) }
        }
    }

    fun updatePreset(id: String) = presetCommand("preset.update", JSONObject().put("id", id), tr(R.string.preset_updated))

    fun renamePreset(id: String, name: String) {
        if (name.isNotBlank()) presetCommand("preset.rename", JSONObject().put("id", id).put("name", name.trim()))
    }

    fun movePreset(id: String, group: String) {
        if (group.isNotBlank()) presetCommand("preset.move", JSONObject().put("id", id).put("group", group.trim()))
    }

    fun deletePreset(id: String) = presetCommand("preset.delete", JSONObject().put("id", id), tr(R.string.preset_deleted))

    /** A photo the camera app has just written to [file] (one of ours): moved into the library. */
    fun importShot(file: File) = importFiles { listOf(file) }

    /** The Gallery tab's photos chosen in select mode (the tab's own choice, by the gallery's ids). */
    var deviceSelected by mutableStateOf<Set<Long>>(emptySet())
        private set

    /** A long press on a gallery photo: select mode, with it chosen. */
    fun startDeviceSelecting(p: DevicePhoto) {
        selecting = true
        deviceSelected = setOf(p.id)
    }

    fun toggleDevice(p: DevicePhoto) {
        deviceSelected = if (p.id in deviceSelected) deviceSelected - p.id else deviceSelected + p.id
    }

    /** Select every gallery photo shown (the select bar's overflow). */
    fun selectAllDevice() {
        selecting = true
        deviceSelected = shownDevicePhotos.map { it.id }.toSet()
    }

    fun selectNoDevice() {
        deviceSelected = emptySet()
    }

    /** A heading tapped while choosing: its photos chosen, or (all of them chosen) not. */
    fun toggleDeviceGroup(photos: List<DevicePhoto>) {
        val ids = photos.map { it.id }.toSet()
        deviceSelected = if (deviceSelected.containsAll(ids)) deviceSelected - ids else deviceSelected + ids
    }

    /** Grid Settings' Select: select mode with nothing chosen yet. */
    fun startDeviceSelectingNone() {
        selecting = true
        deviceSelected = emptySet()
    }

    private fun chosenDevicePhotos() = shownDevicePhotos.filter { it.id in deviceSelected }

    /** Whether Import asks where to (the library, or an album too): only once the library has an album. */
    val importAsksAlbum: Boolean get() = overview?.albums.orEmpty().any { !it.smart && !it.folder }

    /** Select mode's Import on the Gallery tab: the chosen photos into the library (and into [album]). */
    fun importDeviceSelected(album: AlbumInfo? = null) = importDevice(chosenDevicePhotos()) { album?.id }

    /** Import into a new album named [name]: the photos first (and the duplicate question), then the album. */
    fun importDeviceSelectedToNewAlbum(name: String) {
        if (name.isBlank()) return
        importDevice(chosenDevicePhotos()) { e ->
            val made = runCatching { JSONObject(e.command { execute("album.create", JSONObject().put("name", name.trim()).toString()) }).optLong("id", -1L) }.getOrDefault(-1L)
            if (made < 0) {
                say(tr(R.string.the_album_couldn_t_be_made))
                null
            } else {
                made.toULong()
            }
        }
    }

    /** The question Import asks when some chosen photos are in the library already: those photos, and whether all are. */
    class DuplicateQuestion(val photos: List<DevicePhoto>, val all: Boolean, val answer: (Boolean?) -> Unit)

    var duplicateQuestion by mutableStateOf<DuplicateQuestion?>(null)
        private set

    /**
     * Import [photos] from the gallery: each is copied in; any the library has already (the same
     * file) are asked about once for all: import them as photos of their own, skip them (and import
     * the rest), or (when every one is) cancel. Then into the album [album] gives, if any.
     */
    private fun importDevice(photos: List<DevicePhoto>, album: suspend (Engine) -> ULong?) {
        if (photos.isEmpty() || importing) return
        endSelecting()
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            importing = true
            val staged = withContext(Dispatchers.IO) {
                photos.mapNotNull { p -> PhotoFiles.stage(getApplication(), listOf(p.uri), e.stagingDir).firstOrNull()?.let { p to it } }
            }
            // the copies the library has already (by content), by file name (each copy's is its own)
            val same = runCatching {
                val r = JSONObject(e.command { execute("library.importPreview", JSONObject().put("paths", JSONArray(staged.map { it.second.absolutePath })).toString()) })
                val c = r.optJSONArray("candidates") ?: JSONArray()
                (0 until c.length()).mapNotNull { i -> c.optJSONObject(i)?.takeIf { it.has("duplicate") }?.optString("path")?.let { File(it).name } }.toSet()
            }.getOrDefault(emptySet())
            importing = false
            val dups = staged.filter { it.second.name in same }
            val take: Boolean? = if (dups.isEmpty()) {
                false
            } else {
                kotlinx.coroutines.suspendCancellableCoroutine { k -> duplicateQuestion = DuplicateQuestion(dups.map { it.first }, dups.size == staged.size) { a -> if (k.isActive) k.resumeWith(Result.success(a)) } }
            }
            duplicateQuestion = null
            val files = when (take) {
                null -> emptyList()
                true -> staged.map { it.second }
                false -> staged.filter { it.second.name !in same }.map { it.second }
            }
            withContext(Dispatchers.IO) { (staged.map { it.second } - files.toSet()).forEach { it.delete() } }
            if (staged.isEmpty()) say(tr(R.string.import_failed_the_selected_files_couldn_t_be_rea))
            if (files.isEmpty()) return@launch
            importFiles(album(e), duplicates = take == true) { files }
        }
    }

    /** Select mode's Share on the Gallery tab: the chosen photos as they are, to one share sheet. */
    fun shareDeviceSelected() {
        val uris = chosenDevicePhotos().map { it.uri }
        if (uris.isEmpty()) return
        runCatching { PhotoFiles.shareMany(getApplication(), uris, "image/*") }.onFailure { say(it.message) }
    }

    /** Delete from the gallery without asking first (the question's "Don't ask again"), kept between launches. */
    var deviceDeleteUnasked by mutableStateOf(prefs.getBoolean("deviceDeleteUnasked", false))
        private set

    fun stopAskingBeforeDelete(on: Boolean) {
        deviceDeleteUnasked = on
        prefs.edit().putBoolean("deviceDeleteUnasked", on).apply()
    }

    /**
     * Deleting gallery photos: the photos, cut into the batches the system is asked about (up to
     * [DELETE_BATCH] each; Android 10 asks about each photo it won't let go of), how far it got, and
     * (once over) the outcome.
     */
    class DeviceDeletion(val uris: List<Uri>, val batches: List<List<Uri>>) {
        var batch by mutableIntStateOf(0)
        /** Answers so far (each asks for the next request). */
        var answers by mutableIntStateOf(0)
        /** Android 10: the photo of the batch the system is asking about. */
        var pending: Uri? = null
        var stopped by mutableStateOf(false)
        var finishing = false
        var done by mutableStateOf(false)
        var deleted by mutableIntStateOf(0)
    }

    var deviceDeletion by mutableStateOf<DeviceDeletion?>(null)
        private set

    /** Select mode's Delete on the Gallery tab (after its question, unless that's turned off): the chosen photos, batch by batch. */
    fun startDeviceDelete() {
        val uris = chosenDevicePhotos().map { it.uri }
        if (uris.isEmpty()) return
        deviceDeletion = DeviceDeletion(uris, uris.chunked(DELETE_BATCH))
    }

    /** The system's request for the deletion's next batch (null: nothing to ask; the deletion moves on by itself). */
    fun nextDeleteRequest(): android.content.IntentSender? {
        val d = deviceDeletion ?: return null
        val resolver = getApplication<Application>().contentResolver
        while (!d.finishing) {
            val batch = d.batches.getOrNull(d.batch) ?: return finishDelete(d)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                return runCatching { android.provider.MediaStore.createDeleteRequest(resolver, batch).intentSender }.getOrElse {
                    d.batch++
                    null
                } ?: continue
            }
            // Android 10: one by one, asking the person about each the system won't let go of
            var asked: android.content.IntentSender? = null
            for (uri in batch.dropWhile { d.pending != null && it != d.pending }) {
                try {
                    resolver.delete(uri, null, null)
                } catch (x: android.app.RecoverableSecurityException) {
                    d.pending = uri
                    asked = x.userAction.actionIntent.intentSender
                    break
                } catch (_: Exception) {
                }
            }
            if (asked != null) return asked
            d.pending = null
            d.batch++
        }
        return null
    }

    /** The system's answer about the current batch: on to the next, or (refused) stop there. */
    fun deleteBatchAnswered(ok: Boolean) {
        val d = deviceDeletion ?: return
        d.answers++
        if (!ok) {
            d.stopped = true
            finishDelete(d)
            return
        }
        // Android 10: the photo asked about may go now; the batch goes on from it
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        d.batch++
    }

    private fun finishDelete(d: DeviceDeletion): android.content.IntentSender? {
        if (d.finishing) return null
        d.finishing = true
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            // what's gone is what the gallery no longer has
            d.deleted = withContext(Dispatchers.IO) {
                d.uris.count { uri -> runCatching { resolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns._ID), null, null, null)?.use { it.count == 0 } ?: true }.getOrDefault(false) }
            }
            d.done = true
            if (d.deleted > 0) endSelecting()
            refreshDevice()
        }
        return null
    }

    fun closeDeviceDeletion() {
        deviceDeletion = null
    }

    /** Open a photo picked with another app (or the system's picker) from the Gallery tab's folders, as a gallery photo. */
    fun openPickedPhoto(uri: Uri) {
        val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "photo"
        openDevicePhoto(DevicePhoto(-1L, uri, name, System.currentTimeMillis(), 1.0, ""))
    }

    /** Something to tell the person, from outside the view model (the camera couldn't open, say). */
    fun tell(text: String) = say(text)

    private fun importFiles(album: ULong? = null, duplicates: Boolean = false, stage: (Engine) -> List<File>) {
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            importing = true
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { stage(e) }
                if (files.isEmpty()) error(tr(R.string.the_selected_files_couldn_t_be_read))
                try {
                    e.command { `import`(files.map { it.absolutePath }, true, duplicates) }
                } finally {
                    // duplicates and failures stay where they were copied: tidy up
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            // into the album too: the new photos and the ones the library already had
            val added = result.getOrNull()?.let { r -> (r.imported + r.existing).distinct() }.orEmpty()
            if (album != null && added.isNotEmpty()) {
                val ids = JSONArray(added.map { it.toLong() })
                runCatching {
                    e.command {
                        execute("library.select", JSONObject().put("ids", ids).toString())
                        execute("album.addPhotos", JSONObject().put("id", album.toLong()).put("ids", ids).toString())
                    }
                }.onFailure { say(it.message) }
            }
            importing = false
            refreshPhotos()
            result.onSuccess { r ->
                val name = album?.let { id -> overview?.albums?.firstOrNull { it.id == id }?.name }
                say(importSummary(r) + (name?.let { " into $it" } ?: ""))
            }.onFailure { say(tr(R.string.msg_import_failed, it.message.orEmpty())) }
        }
    }

    // ------------------------------------------------------------------ slideshow

    /** The slideshow's photo (an index into [photos]), or null when it isn't running; what it shows. */
    var slideshow by mutableStateOf<Int?>(null)
        private set
    var slideshowImage by mutableStateOf<ImageBitmap?>(null)
        private set
    private var slideSize = IntSize.Zero

    /** The grid's photos full screen, from the first (more › slideshow), or from [photo] (the editor's Start Slideshow). */
    fun startSlideshow(photo: ULong? = null) {
        if (photos.isEmpty()) return
        endSelecting()
        val first = photo?.let { id -> photos.indexOfFirst { it.id == id } }?.takeIf { it >= 0 } ?: 0
        slideshowImage = null
        slideshow = first
        showSlide(first)
    }

    fun stopSlideshow() {
        slideshow = null
        slideshowImage = null
    }

    /** The next (+1) or previous (−1) photo, wrapping. */
    fun stepSlideshow(step: Int) {
        val i = slideshow ?: return
        val n = photos.size
        if (n == 0) return stopSlideshow()
        val next = ((i + step) % n + n) % n
        slideshow = next
        showSlide(next)
    }

    fun onSlideshowSize(size: IntSize) {
        if (size == slideSize) return
        slideSize = size
        slideshow?.let { showSlide(it) }
    }

    /** Photo [i]: its grid thumbnail at once, then its render at the screen's size; the next one rendered ahead. */
    private fun showSlide(i: Int) {
        val e = engine ?: return
        val p = photos.getOrNull(i) ?: return
        thumbnails.peek(thumbnailKey(p))?.let { slideshowImage = it }
        val size = slideSize.takeIf { it.width > 0 && it.height > 0 } ?: return
        viewModelScope.launch {
            val img = withContext(e.viewRenders) {
                runCatching { e.session.renderView(p.id, size.width.toUInt(), size.height.toUInt(), false, false, null).toImageBitmap() }.getOrNull()
            }
            if (slideshow == i && img != null) slideshowImage = img
            photos.getOrNull((i + 1) % photos.size)?.let { n ->
                launch(e.prefetch) { runCatching { e.session.prefetchView(n.id, size.width.toUInt(), size.height.toUInt()) } }
            }
        }
    }

    // ------------------------------------------------------------------ the phone's gallery

    fun showHomeTab(tab: String) {
        homeTab = tab
        prefs.edit().putString("homeTab", tab).apply()
        endSelecting()
        if (tab == "device") refreshDevice()
    }

    fun showDeviceAlbum(album: String?) {
        deviceAlbum = album
    }

    /** Read the gallery again: when the tab shows, after the permission changes, back in the app. */
    fun refreshDevice() {
        val app = getApplication<Application>()
        val access = DeviceMedia.access(app)
        deviceAccess = access
        if (access == DeviceAccess.NONE) {
            devicePhotos = emptyList()
            return
        }
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { runCatching { DeviceMedia.load(app) }.getOrDefault(emptyList()) }
            devicePhotos = list
            if (deviceAlbum != null && list.none { it.album == deviceAlbum }) deviceAlbum = null
        }
    }

    fun peekDeviceThumbnail(p: DevicePhoto): ImageBitmap? = deviceThumbs.peek("${p.id}")

    suspend fun deviceThumbnail(p: DevicePhoto): ImageBitmap? =
        deviceThumbs.load("${p.id}") { withContext(Dispatchers.IO) { DeviceMedia.thumbnail(getApplication(), p, THUMB_EDGE)?.asImageBitmap() } }

    /**
     * Open a photo of the phone's gallery in the editor. LightCraft edits what's in its library, so
     * a copy goes in first (opened again, the same copy is found); left untouched, that copy is
     * taken out again, as the reference app keeps a gallery photo only once it's edited.
     */
    fun openDevicePhoto(p: DevicePhoto) {
        val e = engine ?: return
        if (importing) return
        viewModelScope.launch {
            importing = true
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), listOf(p.uri), e.stagingDir) }
                if (files.isEmpty()) error(tr(R.string.it_couldn_t_be_read))
                try {
                    e.command { `import`(files.map { it.absolutePath }, true, false) }
                } finally {
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            importing = false
            val report = result.getOrElse {
                say(tr(R.string.msg_cant_open, p.name, it.message.orEmpty()))
                return@launch
            }
            val added = report.imported.firstOrNull()
            val id = added ?: report.existing.firstOrNull()
            if (id == null) {
                say(tr(R.string.msg_cant_open, p.name, report.failed.firstOrNull() ?: tr(R.string.msg_lightcraft_cant_read)))
                return@launch
            }
            refreshPhotos()
            val info = runCatching { e.command { photo(id) } }.getOrNull() ?: return@launch
            openEditor(info, DeviceOrigin(p, added != null))
        }
    }

    /**
     * A photo another app opened or edited with LightCraft: into the editor as a gallery photo is (a
     * copy goes into the library, taken out again if it's left untouched), once the engine is up.
     */
    fun openSharedPhoto(uri: Uri) {
        viewModelScope.launch {
            lightcraft.engine.await().getOrNull() ?: return@launch
            // the view model takes the engine a moment after it's up
            repeat(100) { if (engine == null) kotlinx.coroutines.delay(50) }
            val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "photo"
            showHomeTab("library")
            openDevicePhoto(DevicePhoto(-1L, uri, name, System.currentTimeMillis(), 1.0, ""))
        }
    }

    /** Leaving [ed]: a gallery photo's copy that this visit added and that wasn't touched goes again. */
    private suspend fun discardUntouched(ed: EditorState) {
        val origin = ed.device ?: return
        if (!origin.added) return
        val e = engine ?: return
        val info = runCatching { e.command { photo(ed.photoId) } }.getOrNull() ?: return
        if (info.edited || info.rating > 0u || info.flag != PhotoFlag.UNFLAGGED) return
        runCatching { e.command { discardPhoto(ed.photoId) } }
        refreshPhotos()
    }

    /** Show [v] (a view of the library or an album); the filter stays. */
    fun showView(v: LibraryView, afterLoad: (() -> Unit)? = null) {
        val e = engine ?: return
        view = v
        endSelecting()
        val source = JSONObject().put(
            "kind",
            when (v.kind) {
                "recentlyAdded" -> "recentlyAdded"
                "deleted" -> "recentlyDeleted"
                "album" -> "album"
                else -> "all"
            },
        )
        v.albumId?.let { source.put("id", it.toLong()) }
        viewModelScope.launch {
            runCatching { e.command { execute("library.source", source.toString()) } }.onFailure { say(it.message) }
            applyFilter()
            afterLoad?.invoke()
        }
    }

    fun updateFilter(f: LibraryFilter) {
        filter = f
        viewModelScope.launch { applyFilter() }
    }

    /** The filter sheet's choices, the search words and the view's own condition (edited or not), as one engine filter. */
    private suspend fun applyFilter() {
        val e = engine ?: return
        val f = filter
        val json = JSONObject()
        if (f.rating > 0) json.put("rating", f.rating).put("ratingOp", f.ratingOp)
        f.flag?.let { json.put("flag", it) }
        f.kind?.let { json.put("kind", it) }
        f.camera?.let { json.put("camera", it) }
        f.person?.let { json.put("person", it) }
        f.place?.let { json.put("place", it) }
        f.keyword?.let { json.put("keyword", it) }
        if (f.text.isNotBlank()) json.put("text", f.text.trim())
        val edited = f.edited ?: when (view.kind) {
            "edited" -> true
            "unedited" -> false
            else -> null
        }
        edited?.let { json.put("edited", it) }
        runCatching {
            e.command {
                execute("library.clearFilter", "{}")
                if (json.length() > 0) execute("library.filter", json.toString())
            }
        }.onFailure { say(it.message) }
        refreshPhotos()
    }

    /** Sort by [key] (the sort sheet's keys), keeping the direction. */
    fun sortBy(key: String) {
        sortKey = key
        applySort()
    }

    /** The sort sheet's Reverse order. */
    fun reverseSort() {
        newestFirst = !newestFirst
        applySort()
    }

    private fun applySort() {
        val e = engine ?: return
        val params = JSONObject().put("key", sortKey).put("ascending", !newestFirst).put("group", "none").toString()
        viewModelScope.launch {
            runCatching { e.command { execute("library.sort", params) } }.onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    fun setJustifiedGrid(on: Boolean) {
        justified = on
        prefs.edit().putBoolean("justified", on).apply()
    }

    /** `none`, `year`, `month`, `day` or `hour`. */
    fun setSegments(unit: String) {
        segmentBy = unit
        prefs.edit().putString("segmentBy", unit).apply()
    }


    /** A new album named [name], with the selected photos in it when selecting. */
    fun createAlbum(name: String) {
        val e = engine ?: return
        if (name.isBlank()) return
        val ids = selected.toList()
        viewModelScope.launch {
            runCatching {
                e.command {
                    val made = JSONObject(execute("album.create", JSONObject().put("name", name.trim()).toString()))
                    val id = made.optLong("id", -1L)
                    if (ids.isNotEmpty() && id >= 0) {
                        val list = JSONArray(ids.map { it.toLong() })
                        execute("library.select", JSONObject().put("ids", list).toString())
                        execute("album.addPhotos", JSONObject().put("id", id).put("ids", list).toString())
                    }
                }
            }.onSuccess {
                // made from the selection: done with it, as when adding to an album
                if (ids.isNotEmpty()) endSelecting()
                say(tr(R.string.msg_album_created, name.trim()))
            }.onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Rename album [a]; the title follows when it's the album on show. */
    fun renameAlbum(a: AlbumInfo, name: String) {
        val e = engine ?: return
        val n = name.trim()
        if (n.isEmpty() || n == a.name) return
        viewModelScope.launch {
            runCatching { e.command { execute("album.rename", JSONObject().put("id", a.id.toLong()).put("name", n).toString()) } }
                .onSuccess { if (view.albumId == a.id) view = LibraryView.album(a.id, n) }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /**
     * Delete album [a] (a folder: with everything in it): the photos stay in the library, and Undo
     * brings it all back. When the album on show goes, the view goes to all photos.
     */
    fun deleteAlbum(a: AlbumInfo) {
        val e = engine ?: return
        val gone = albumTree(a.id)
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("album.delete", JSONObject().put("id", a.id.toLong()).put("contents", a.folder).toString())
                    historyDepth()
                }
            }
                .onSuccess { depth ->
                    if (view.albumId in gone) showView(LibraryView.ALL)
                    sayUndoable(tr(R.string.msg_deleted_name, a.name), depth)
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** The open photo's metadata for Info and rating (null until read). */
    var photoMeta by mutableStateOf<PhotoMeta?>(null)
        private set

    /** The library's import defaults (`library.preferences ▸ import`): a raw preset, a copyright; null until read. */
    var importDefaults by mutableStateOf<JSONObject?>(null)
        private set

    fun loadImportDefaults() = importPreferences(JSONObject())

    /** Change the import defaults: [import] holds what changes (`rawPreset`: an id or `default`, `copyright`). */
    fun changeImportDefaults(import: JSONObject) = importPreferences(JSONObject().put("import", import))

    private fun importPreferences(params: JSONObject) {
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { JSONObject(e.command { execute("library.preferences", params.toString()) }) }
                .onSuccess { importDefaults = it.optJSONObject("import") ?: JSONObject() }
                .onFailure { say(it.message) }
        }
    }

    /** The photo [photoMeta] is of. */
    var photoMetaOf by mutableStateOf<ULong?>(null)
        private set

    /** Which of File Info's five sets of lines shows (a tap on it goes to the next), kept between launches. */
    var fileInfoVariant by mutableStateOf(prefs.getInt("fileInfoVariant", 0).coerceIn(0, 4))
        private set

    fun nextFileInfo() {
        fileInfoVariant = (fileInfoVariant + 1) % 5
        prefs.edit().putInt("fileInfoVariant", fileInfoVariant).apply()
    }

    fun loadPhotoMeta() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("photo.inspect", JSONObject().put("id", ed.photoId.toLong()).toString()) } }
                .onSuccess { json ->
                    if (editor === ed) {
                        photoMeta = parsePhotoMeta(json)
                        photoMetaOf = ed.photoId
                    }
                }
                .onFailure { say(it.message) }
        }
    }

    /** Info and rating's metadata: the open photo's [field] (`title`, `caption` or `copyright`) set to [value]. */
    fun setPhotoMeta(field: String, value: String) = writePhotoMeta(JSONObject().put(field, value.trim()))

    /** The open photo's keywords replaced by [keywords]. */
    fun setPhotoKeywords(keywords: List<String>) = writePhotoMeta(JSONObject().put("keywords", JSONArray(keywords)))

    private fun writePhotoMeta(params: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        params.put("ids", JSONArray(listOf(ed.photoId.toLong())))
        viewModelScope.launch {
            runCatching { e.command { execute("photo.setMeta", params.toString()) } }
                .onSuccess { loadPhotoMeta() }
                .onFailure { say(it.message) }
        }
    }

    /** Organize: the open photo added to [album] (one undo step). */
    fun addOpenPhotoToAlbum(album: AlbumInfo) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("album.addPhotos", JSONObject().put("id", album.id.toLong()).put("ids", JSONArray(listOf(ed.photoId.toLong()))).toString())
                    history()
                }
            }
                .onSuccess {
                    ed.history = it
                    say(tr(R.string.msg_added_to, album.name))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Organize's Move to album: the open photo out of the album on show and into [album] (one step). */
    fun moveOpenPhotoToAlbum(album: AlbumInfo) {
        val ed = editor ?: return
        val e = engine ?: return
        val from = view.albumId ?: return addOpenPhotoToAlbum(album)
        viewModelScope.launch {
            runCatching {
                e.command {
                    val ids = JSONArray(listOf(ed.photoId.toLong()))
                    beginAdjustment("Move to Album")
                    try {
                        execute("album.addPhotos", JSONObject().put("id", album.id.toLong()).put("ids", ids).toString())
                        execute("album.removePhotos", JSONObject().put("id", from.toLong()).put("ids", ids).toString())
                    } finally {
                        endAdjustment()
                    }
                    history()
                }
            }
                .onSuccess {
                    ed.history = it
                    say(tr(R.string.msg_moved_to, album.name))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Album or folder [id] and everything inside it. */
    fun albumTree(id: ULong): Set<ULong> {
        val all = overview?.albums.orEmpty()
        val tree = linkedSetOf(id)
        var i = 0
        while (i < tree.size) {
            val parent = tree.elementAt(i++)
            all.filter { it.parent == parent }.forEach { tree += it.id }
        }
        return tree
    }

    /** The photo in the editor becomes the cover of the album on show. */
    fun useAsAlbumCover() {
        val ed = editor ?: return
        val e = engine ?: return
        val album = view.albumId ?: return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("album.setCover", JSONObject().put("id", album.toLong()).put("photo", ed.photoId.toLong()).toString())
                    history()
                }
            }
                .onSuccess {
                    ed.history = it
                    say(tr(R.string.album_cover_set))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    // select mode

    fun startSelecting(first: ULong? = null) {
        selecting = true
        selected = setOfNotNull(first)
    }

    fun endSelecting() {
        selecting = false
        selected = emptySet()
        deviceSelected = emptySet()
        addTarget = null
    }

    /** The album or folder whose menu is open (a long press in the albums), and the dialog it led to. */
    var albumMenu by mutableStateOf<AlbumInfo?>(null)
    var albumDialog by mutableStateOf<AlbumDialog?>(null)

    /** An album's Add photos: picking from All photos, then ADD puts them in this album. */
    var addTarget by mutableStateOf<AlbumInfo?>(null)
        private set

    fun startAddingTo(album: AlbumInfo) {
        showView(LibraryView.ALL)
        selecting = true
        selected = emptySet()
        addTarget = album
    }

    /** ADD: the chosen photos into the album being added to, which then shows. */
    fun addChosenToTarget() {
        val album = addTarget ?: return
        val n = selected.size
        onSelected("album.addPhotos", JSONObject().put("id", album.id.toLong())) {
            say(trn(R.plurals.added_photos_to, n, n, album.name))
            showView(LibraryView.album(album.id, album.name))
        }
    }

    /** How the albums are listed (`time`: as made, `title`, `count`) and whether upward, kept between launches. */
    var albumSort by mutableStateOf(prefs.getString("albumSort", "title") ?: "title")
        private set
    var albumSortUp by mutableStateOf(prefs.getBoolean("albumSortUp", true))
        private set

    /** SORT BY: [by] the albums' order; chosen again, its direction turns. */
    fun sortAlbums(by: String) {
        albumSortUp = if (by == albumSort) !albumSortUp else by == "title"
        albumSort = by
        prefs.edit().putString("albumSort", by).putBoolean("albumSortUp", albumSortUp).apply()
    }

    /** A new album or ([folder]) folder named [name], in folder [parent] (none: the top level). */
    fun createAlbumIn(name: String, parent: ULong?, folder: Boolean) {
        val e = engine ?: return
        if (name.isBlank()) return
        val params = JSONObject().put("name", name.trim()).put("folder", folder)
        parent?.let { params.put("parent", it.toLong()) }
        viewModelScope.launch {
            runCatching { e.command { execute("album.create", params.toString()) } }
                .onSuccess { say(if (folder) tr(R.string.msg_folder_created, name.trim()) else tr(R.string.msg_album_created, name.trim())) }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Move to: album or folder [a] into folder [parent] (none: the top level). */
    fun moveAlbum(a: AlbumInfo, parent: ULong?) {
        val e = engine ?: return
        val params = JSONObject().put("id", a.id.toLong())
        parent?.let { params.put("parent", it.toLong()) }
        viewModelScope.launch {
            runCatching { e.command { execute("album.move", params.toString()) } }.onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** An album's Slideshow: the album shows, then its photos play. */
    fun albumSlideshow(a: AlbumInfo) = showView(LibraryView.album(a.id, a.name)) { startSlideshow() }

    fun toggleSelected(id: ULong) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun selectAll() {
        selected = if (selected.size == photos.size) emptySet() else photos.map { it.id }.toSet()
    }

    /** Select mode's Select None: nothing chosen, still selecting. */
    fun selectNone() {
        selected = emptySet()
    }

    /**
     * Run [command] with the selected photos' ids added to [params], then leave select mode if [done];
     * [after] gets the step's mark (for an Undo, see [sayUndoable]).
     */
    private fun onSelected(command: String, params: JSONObject = JSONObject(), done: Boolean = true, after: ((ULong) -> Unit)? = null) {
        val e = engine ?: return
        if (selected.isEmpty()) return
        val ids = JSONArray(selected.map { it.toLong() })
        params.put("ids", ids)
        viewModelScope.launch {
            runCatching {
                e.command {
                    // the engine's selection too: its photo commands need one
                    execute("library.select", JSONObject().put("ids", ids).toString())
                    execute(command, params.toString())
                    historyDepth()
                }
            }
                .onSuccess { depth ->
                    if (done) endSelecting()
                    after?.invoke(depth)
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    fun rateSelected(stars: Int) = onSelected("photo.rate", JSONObject().put("rating", stars), done = false)

    /** Select mode's Share is exporting (its button waits). */
    var sharingSelected by mutableStateOf(false)
        private set

    /** Select mode's Share: the selected photos exported as the last export was, to one share sheet. */
    fun shareSelected() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.isEmpty() || sharingSelected) return
        sharingSelected = true
        val options = exportChoice.json()
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = runCatching {
                withContext(Dispatchers.IO) { ids.map { id -> e.session.export(id, options).let { f -> PhotoFiles.shareable(app, f) to f.mimeType } } }
            }
            sharingSelected = false
            result
                .onSuccess { files -> PhotoFiles.shareMany(app, files.map { it.first }, files.map { it.second }.distinct().singleOrNull() ?: "image/*") }
                .onFailure { say(tr(R.string.msg_export_failed, it.message.orEmpty())) }
        }
    }

    /** Select mode's Save: the selected photos are being exported (one at a time). */
    var savingSelected by mutableStateOf(false)
        private set

    /** Select mode's Save: each selected photo exported as the last export was, into Pictures/LightCraft. */
    fun saveSelected() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.isEmpty() || savingSelected) return
        savingSelected = true
        val options = exportChoice.json()
        endSelecting()
        viewModelScope.launch {
            val app = getApplication<Application>()
            var done = 0
            var failed = 0
            for (id in ids) {
                runCatching { withContext(Dispatchers.IO) { PhotoFiles.saveToPictures(app, e.session.export(id, options)) } }
                    .onSuccess { done++ }
                    .onFailure { failed++ }
                if (ids.size > 1 && done + failed < ids.size) say(tr(R.string.saving_progress, "${done + failed}", "${ids.size}"))
            }
            savingSelected = false
            say(if (failed == 0) trn(R.plurals.saved_photos, done, done) else tr(R.string.msg_export_failed, "$failed / ${ids.size}"))
        }
    }

    /** Select mode's Sync edits: the first selected photo's edits on the others (crop, masks and spots aside). */
    fun syncSelected() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.size < 2) return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("library.select", JSONObject().put("ids", JSONArray(ids.map { it.toLong() })).put("active", ids.first().toLong()).toString())
                    execute("develop.sync", "{}")
                }
            }
                .onSuccess {
                    endSelecting()
                    say(trn(R.plurals.synced_photos, ids.size - 1, ids.size - 1))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Merging photos (HDR, panorama): the merge runs, Select mode's merges wait. */
    var merging by mutableStateOf(false)
        private set

    /**
     * Select mode's HDR Merge (`merge.hdr`) or Panorama (`merge.panorama`): the selected photos
     * merged, aligned, into a new photo of the library (a DNG), off the main thread.
     */
    fun mergeSelected(kind: String) {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.size < 2 || merging) return
        merging = true
        say(tr(R.string.msg_merging))
        viewModelScope.launch {
            val params = JSONObject().put("ids", JSONArray(ids.map { it.toLong() }))
            if (kind == "merge.hdr") params.put("deghost", "medium")
            runCatching { e.command { execute(kind, params.toString()) } }
                .onSuccess {
                    endSelecting()
                    say(tr(R.string.msg_merged))
                }
                .onFailure { say(tr(R.string.msg_merge_failed, engineText(it.message ?: ""))) }
            merging = false
            refreshPhotos()
        }
    }

    /** Select mode's Match Exposure: every selected photo's exposure set to give the first one's total exposure. */
    fun matchExposureSelected() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.size < 2) return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("library.select", JSONObject().put("ids", JSONArray(ids.map { it.toLong() })).put("active", ids.first().toLong()).toString())
                    JSONObject(execute("develop.matchExposure", "{}"))
                }
            }
                .onSuccess { r ->
                    endSelecting()
                    val n = r.optJSONArray("changed")?.length() ?: r.optInt("changed")
                    say(trn(R.plurals.matched_photos, n, n))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Select mode's Move to: the selected photos out of the album on show and into [album]. */
    fun moveSelectedToAlbum(album: AlbumInfo) {
        val from = view.albumId ?: return addSelectedToAlbum(album)
        val n = selected.size
        onSelected("album.addPhotos", JSONObject().put("id", album.id.toLong()), done = false) {
            onSelected("album.removePhotos", JSONObject().put("id", from.toLong())) { say(trn(R.plurals.moved_photos_to, n, n, album.name)) }
        }
    }

    /** Select mode's Set As Cover: the one selected photo becomes the album's cover. */
    fun setSelectedAsCover() {
        val album = view.albumId ?: return
        val photo = selected.singleOrNull() ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("album.setCover", JSONObject().put("id", album.toLong()).put("photo", photo.toLong()).toString()) } }
                .onSuccess {
                    endSelecting()
                    say(tr(R.string.album_cover_set))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /**
     * Select mode's Edit Info: on every selected photo, the title, caption and copyright given (empty
     * clears them), the [rating] and the [flag] (`pick`, `reject`, `none`); null leaves one as it is.
     */
    fun editSelectedInfo(meta: Map<String, String>, rating: Int?, flag: String?) {
        val e = engine ?: return
        val ids = JSONArray(selected.map { it.toLong() })
        if (selected.isEmpty()) return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("library.select", JSONObject().put("ids", ids).toString())
                    if (meta.isNotEmpty()) execute("photo.setMeta", JSONObject(meta).put("ids", ids).toString())
                    rating?.let { execute("photo.rate", JSONObject().put("ids", ids).put("rating", it).toString()) }
                    flag?.let { execute("photo.flag", JSONObject().put("ids", ids).put("flag", it).toString()) }
                }
            }
                .onSuccess {
                    endSelecting()
                    say(tr(R.string.info_updated))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    fun flagSelected(flag: String) = onSelected("photo.flag", JSONObject().put("flag", flag), done = false)

    fun pasteToSelected() = onSelected("develop.paste") { say(tr(R.string.settings_pasted)) }

    fun addSelectedToAlbum(album: AlbumInfo) =
        onSelected("album.addPhotos", JSONObject().put("id", album.id.toLong())) { say(tr(R.string.msg_added_to, album.name)) }

    /** Move the selected photos to Recently Deleted (Undo brings them back). */
    fun deleteSelected() {
        val n = selected.size
        onSelected("photo.delete") { depth -> sayUndoable(trn(R.plurals.removed_photos, n, n), depth) }
    }

    /** An album of your own is on show (not a smart one, whose photos follow its rules): Delete asks there. */
    fun inPlainAlbum(): Boolean = view.albumId?.let { id -> overview?.albums?.find { it.id == id } }?.let { !it.smart } == true

    /** In an album: take the selected photos out of it (they stay in the library; Undo puts them back). */
    fun removeSelectedFromAlbum() {
        val album = view.albumId ?: return
        val name = view.name
        onSelected("album.removePhotos", JSONObject().put("id", album.toLong())) { depth -> sayUndoable(tr(R.string.msg_removed_from, name), depth) }
    }

    fun restoreSelected() = onSelected("photo.restore") { say(tr(R.string.restored)) }

    /** Deleted's Restore All. */
    fun restoreAll() {
        selected = photos.map { it.id }.toSet()
        restoreSelected()
    }

    /** Deleted's Permanently Delete All (asked first). */
    fun deleteAllPermanently() {
        selected = photos.map { it.id }.toSet()
        deleteSelectedPermanently()
    }

    /** How the slideshow moves from photo to photo (`none`, `fade`, `wipe`, `flip`) and how long each stays (s), kept between launches. */
    var slideTransition by mutableStateOf(prefs.getString("slideTransition", "fade") ?: "fade")
        private set
    var slideSeconds by mutableStateOf(prefs.getInt("slideSeconds", 4))
        private set

    fun setSlideshow(transition: String = slideTransition, seconds: Int = slideSeconds) {
        slideTransition = transition
        slideSeconds = seconds.coerceIn(1, 10)
        prefs.edit().putString("slideTransition", slideTransition).putInt("slideSeconds", slideSeconds).apply()
    }

    /** Deleted's Delete: the photos go for good, the library's copies of them too (nothing on the phone takes it back). */
    fun deleteSelectedPermanently() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            runCatching { e.command { deletePermanently(ids) } }
                .onSuccess {
                    endSelecting()
                    say(tr(R.string.deleted_permanently))
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    private fun importSummary(r: ImportReport): String = buildString {
        val n = r.imported.size
        append(trn(R.plurals.imported_photos, n, n))
        if (r.duplicates > 0u) append(tr(R.string.msg_already_in_library, "${r.duplicates}"))
        if (r.failed.isNotEmpty()) append(tr(R.string.msg_couldnt_import, r.failed.joinToString("; ")))
    }

    /** Whether the engine may render on the GPU (null while it loads). */
    suspend fun gpuEnabled(): Boolean? {
        val e = engine ?: return null
        return runCatching { JSONObject(e.command { execute("app.gpu", "") }).optBoolean("enabled", true) }.getOrNull()
    }

    fun setGpu(on: Boolean) {
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { execute("app.gpu", JSONObject().put("enabled", on).toString()) } }.onFailure { say(it.message) } }
    }

    /** The phone's space and what the library takes, for Local storage. */
    suspend fun storageInfo(): StorageInfo = withContext(Dispatchers.IO) {
        val library = engine?.libraryDir
        val stat = runCatching { StatFs(getApplication<Application>().filesDir.path) }.getOrNull()
        StorageInfo(
            deviceTotal = stat?.totalBytes ?: 0L,
            deviceFree = stat?.availableBytes ?: 0L,
            libraryBytes = library?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L,
            photos = photos.size,
            libraryPath = library?.absolutePath ?: tr(R.string.the_demo_library_in_memory),
        )
    }

    /** Engine version, GPU, memory and licences, for About. */
    suspend fun about(): String {
        val e = engine ?: return loadError ?: tr(R.string.the_engine_is_still_loading)
        val gpu = runCatching { JSONObject(e.command { execute("app.gpu", "") }) }.getOrNull()
        val memory = runCatching { JSONObject(e.command { execute("library.memory", "") }) }.getOrNull()
        return buildString {
            appendLine(tr(R.string.about_engine, engineVersion()))
            appendLine()
            if (gpu != null) {
                val adapter = gpu.optString("adapter").takeIf { it.isNotBlank() && it != "null" }
                val reason = gpu.optString("reason").takeIf { it.isNotBlank() && it != "null" }
                appendLine(if (gpu.optBoolean("available")) tr(R.string.about_gpu_on, adapter ?: tr(R.string.about_gpu_on_short)) else tr(R.string.about_gpu_off, reason ?: tr(R.string.about_no_gpu)))
            }
            memory?.let {
                val used = it.optLong("engineBytes", it.optLong("engine_bytes"))
                appendLine(tr(R.string.about_memory, "${used shr 20}", "${it.optLong("budget") shr 20}"))
            }
            appendLine(trn(R.plurals.photos_in_library, photos.size, photos.size))
            e.problem?.let { appendLine(tr(R.string.about_library_problem, it)) }
            appendLine()
            append(tr(R.string.inter_font_sil_open_font_license_1_1_uniffi_mpl))
        }.trim()
    }

    // ------------------------------------------------------------------ editor

    fun openEditor(p: PhotoInfo, device: DeviceOrigin? = null) {
        val e = engine ?: return
        val ed = EditorState(p.id, p, device)
        // stepping from photo to photo: same view, same tool and section
        editor?.let {
            if (it.photoId != p.id) viewModelScope.launch { discardUntouched(it) }
            ed.viewport = it.viewport
            ed.shellTab = it.shellTab
            ed.effectsTab = it.effectsTab
            ed.developTab = it.developTab
            ed.detailTab = it.detailTab
            ed.presetTab = it.presetTab
            ed.cropTab = it.cropTab
        }
        ed.image = thumbnails.peek(thumbnailKey(p)) // a stand-in until the view is rendered
        // the other photo's comparison picture is let go
        viewModelScope.launch { withContext(e.viewRenders) { runCatching { e.session.clearCompare() } } }
        ed.openedAt = android.os.SystemClock.elapsedRealtime()
        editor = ed
        // what the desktop loupe shows meanwhile: the last view render, a raw's embedded JPEG or a thumbnail
        viewModelScope.launch {
            val metrics = getApplication<Application>().resources.displayMetrics
            val edge = max(metrics.widthPixels, metrics.heightPixels).coerceAtMost(2560).toUInt()
            val quick = withContext(e.looks) { runCatching { e.session.renderQuickView(p.id, edge) }.getOrNull()?.let { it to it.toImageBitmap() } }
            if (quick != null && editor === ed && !ed.rendered) {
                ed.image = quick.second
                ed.histogram = quick.first.histogram
            }
        }
        viewModelScope.launch {
            runCatching {
                e.command {
                    openPhoto(p.id)
                    // its settings as opened, for Reset › To Open
                    ed.openSettings = runCatching { JSONObject(execute("photo.inspect", JSONObject().put("id", p.id.toLong()).toString())).optJSONObject("develop")?.toString() }.getOrNull()
                    Snapshot(developControls(), developState(), history(), photo(p.id))
                }
            }
                .onSuccess { ed.update(it) }
                .onFailure { say(tr(R.string.msg_cant_open, p.fileName, it.message.orEmpty())) }
            requestView()
        }
    }

    /** What an edit can change, read back from the engine in one go. */
    private class Snapshot(val controls: List<DevelopControl>, val state: DevelopState?, val history: EditHistory, val info: PhotoInfo?)

    private fun MobileSession.snapshot(id: ULong) = Snapshot(developControls(), developState(), history(), photo(id))

    private fun EditorState.update(s: Snapshot) {
        controls = s.controls
        state = s.state
        history = s.history
        s.info?.let { info = it }
    }

    /** Back: out of Profiles, a range picker or Masking (as Cancel), out of a sub-panel, off the white balance selector, then out of the editor. */
    fun back() {
        val ed = editor ?: return
        when {
            ed.immersive -> ed.immersive = false
            ed.tool == MainTool.CROP -> cancelCrop()
            ed.rangePicker != null -> cancelRangePicker()
            ed.maskingMode -> cancelMasking()
            ed.section == EditSection.PROFILES && ed.tool == MainTool.EDIT -> cancelProfiles()
            ed.targeting != null -> ed.targeting = null
            ed.sub != null -> ed.sub = null
            ed.pickingWb -> ed.pickingWb = false
            else -> closeEditor()
        }
    }

    fun closeEditor() {
        val ed = editor ?: return
        editor = null
        val e = engine ?: return
        viewModelScope.launch {
            runCatching {
                e.command {
                    // the history's floor and the view first: nothing after may leave them set
                    this.closeEditor()
                    releaseView()
                    if (ed.adjusting != null) endAdjustment()
                }
            }
            discardUntouched(ed)
            refreshPhotos()
        }
    }

    fun onViewport(size: IntSize) {
        val ed = editor ?: return
        if (size == ed.viewport) return
        ed.viewport = size
        requestView()
    }

    /**
     * The photo settled at [zoom], moved by [pan] (a pinch, a drag or a double-tap ended): zoomed in,
     * the part on screen is rendered sharp over the whole photo (the reference's two layers), so a
     * zoomed view costs what the screen shows, whatever the zoom.
     */
    fun onViewMoved(zoom: Float, pan: Offset) {
        val ed = editor ?: return
        ed.zoom = zoom.coerceAtLeast(1f)
        ed.pan = pan
        requestDetail()
    }

    fun showBefore(before: Boolean) {
        val ed = editor ?: return
        if (ed.showingBefore == before) return
        ed.showingBefore = before
        requestView()
    }

    private fun requestView(draft: Boolean = false) {
        val ed = editor ?: return
        val vp = ed.viewport
        if (vp.width <= 0 || vp.height <= 0) return
        // the whole photo at the view's size (zoomed in, [requestDetail] adds the part on screen);
        // drafts (slider drags) smaller, so they keep up with the finger: about a third of a
        // megapixel whatever the screen's density, never more than half the view's size
        val scale = if (draft) draftScale(vp) else 1f
        val w = (vp.width * scale).roundToInt().coerceAtLeast(1)
        val h = (vp.height * scale).roundToInt().coerceAtLeast(1)
        val mask = viewMask(ed)
        // Crop's Aspect shows the whole photo under its frame; its Geometry, the photo as it comes out
        // Guided Upright draws its guides on the photo as the crop tool shows it
        val cropView = ed.tool == MainTool.CROP && (ed.cropTab != "geometry" || ed.state?.upright == "guided")
        viewRequests.value = ViewRequest(ed.photoId, w, h, draft, ed.showingBefore && ed.tool != MainTool.CROP, cropView, mask, ++requestSeq, viewTag)
        armPresentDeadline(requestSeq)
    }

    /**
     * A draft's scale of the view: a pixel budget ([DRAFT_PIXELS]) rather than a fixed share, as a
     * fixed 0.6 still asked a high-density phone (a Pixel 9 Pro's view is about 1280 × 1900 px) for
     * close to a megapixel at every move of a slider. Upscaled on screen, the draft is soft for
     * the moment of the drag, then the full-quality render replaces it.
     */
    private fun draftScale(vp: IntSize): Float {
        val pixels = vp.width.toFloat() * vp.height.toFloat()
        // a warm phone: smaller drafts during the drag (never a smaller full render)
        val heat = engine?.chip?.draftFactor() ?: 1f
        return if (pixels <= 0f) 0.5f else kotlin.math.sqrt(draftPixels * heat / pixels).coerceIn(0.2f, if (draftOnGpu) 1f else 0.6f)
    }

    /** The mask the view shows over the photo, as the masking options ask (none outside Masking). */
    private fun viewMask(ed: EditorState): MaskOverlay? = ed.selectedMask.takeIf { ed.tool == MainTool.MASKING && ed.showMaskOverlay }
        // Color Overlay draws as the reference's does (the engine's `tint`)
        ?.let { MaskOverlay(it, if (maskOverlayMode == "color") "tint" else maskOverlayMode, maskOverlayColor.toUInt(), maskOverlayOpacity.toUByte()) }
        // else the clipping warnings, when they are on (not while cropping)
        ?: MaskOverlay(0u, "clipWarnings", 0u, 0u).takeIf { clipWarnings && ed.tool != MainTool.CROP && !ed.showingBefore }

    /**
     * Zoomed in, ask for the part of the photo on screen at the zoom (never past the photo's own
     * pixels: beyond 100 % it is magnified), to draw sharp over the whole-photo render.
     */
    private fun requestDetail() {
        val ed = editor ?: return
        val base = ed.image
        val vp = ed.viewport
        // (a lens blur is measured on the whole picture: no sharp window over it)
        val blurred = (ed.control("lensBlur.amount")?.value ?: 0.0) > 0.0
        val wanted = base?.takeIf { !ed.showingCropView && ed.tool != MainTool.CROP && !blurred }
            ?.let { detailWindow(vp, IntSize(it.width, it.height), ed.info.width.toInt(), engine?.zoomEdge ?: 2560, ed.zoom, ed.pan) }
        if (base == null || wanted == null) {
            detailRequests.value = null
            ed.detail = null
            return
        }
        val (frame, rect) = wanted
        val current = ed.detail
        // what is on screen is already there
        if (current != null && current.base === base && current.frame == frame && current.window.covers(rect)) return
        detailRequests.value = DetailRequest(ed.photoId, frame, rect, ed.showingBefore, viewMask(ed), base)
    }

    private suspend fun renderDetails(e: Engine) {
        detailRequests.filterNotNull().collect { req ->
            val ed = editor?.takeIf { it.photoId == req.photo && it.image === req.base } ?: return@collect
            val w = req.window
            val image = withContext(e.viewRenders) {
                runCatching {
                    e.session.renderViewWindow(
                        req.photo, req.frame.width.toUInt(), req.frame.height.toUInt(),
                        w.left.toUInt(), w.top.toUInt(), w.width.toUInt(), w.height.toUInt(), req.before, req.mask,
                    )?.toImageBitmap()
                }.getOrNull()
            }
            // (a failed or refused window leaves the whole photo, magnified: never a blank view)
            if (editor === ed && ed.image === req.base && detailRequests.value === req) {
                ed.detail = image?.let { ViewDetail(it, req.frame, IntRect(w.left, w.top, w.left + it.width, w.top + it.height), req.base) }
            }
        }
    }

    /**
     * A draft that a newer request makes pointless: the drag has ended (the full-quality render is
     * asked for) or another photo is shown. A newer draft does not: showing each draft as it comes
     * is what keeps the photo moving with the finger.
     */
    private fun obsolete(req: ViewRequest): Boolean {
        val latest = viewRequests.value ?: return false
        return req.draft && latest.seq > req.seq && (!latest.draft || latest.photo != req.photo)
    }

    private suspend fun renderViews(e: Engine) {
        viewRequests.filterNotNull().collect { first ->
            var req = first
            // into the GPU's surface, a draft starts at the screen's next frame with the latest value:
            // one render per frame shown, the late ones never rendered
            if (req.draft && surfaceReady && !req.crop) {
                awaitVsync(e)
                viewRequests.value?.takeIf { it.photo == req.photo && it.seq > req.seq }?.let { req = it }
            }
            if (req.seq <= lastRenderedSeq) return@collect
            lastRenderedSeq = req.seq
            val ed = editor?.takeIf { it.photoId == req.photo } ?: return@collect
            if (obsolete(req)) return@collect
            renderingSince = android.os.SystemClock.elapsedRealtime()
            val t0 = System.nanoTime()
            try {
                renderView(e, ed, req)
            } finally {
                renderingSince = null
                // the frame's work, told to the system (ADPF), so it wakes the right cores at the right time
                frameNanos = System.nanoTime() - t0
                e.chip.frameDone(frameNanos)
            }
        }
    }

    /** [req] on screen: drawn by the GPU into its surface, or else rendered into a bitmap Compose draws. */
    private suspend fun renderView(e: Engine, ed: EditorState, req: ViewRequest) {
        run {
            if (surfaceReady && !req.crop && presentView(e, ed, req)) return
            ed.rendering = true
            var engineMs = 0f
            var bitmapMs = 0f
            val result = withContext(e.viewRenders) {
                runCatching {
                    val t0 = System.nanoTime()
                    val img = if (req.crop) {
                        e.session.renderCropView(req.photo, req.width.toUInt(), req.height.toUInt(), req.draft)
                    } else {
                        e.session.renderView(req.photo, req.width.toUInt(), req.height.toUInt(), req.draft, req.before, req.mask)
                    }
                    val t1 = System.nanoTime()
                    engineMs = (t1 - t0) / 1e6f
                    // finished too late to be of use: not even turned into a bitmap
                    if (obsolete(req)) {
                        null
                    } else {
                        val bitmap = if (req.draft) draftBitmaps.fill(img) else img.toImageBitmap()
                        bitmapMs = (System.nanoTime() - t1) / 1e6f
                        img.histogram to bitmap
                    }
                }
            }
            // (an obsolete draft is dropped: the newer request it gave way to is rendered next)
            if (editor === ed && result.isSuccess && result.getOrNull() == null) {
                ed.rendering = false
                return
            }
            if (editor === ed) {
                result
                    .mapCatching { checkNotNull(it) }
                    .onSuccess { (histogram, bitmap) ->
                        ed.image = bitmap
                        // (drawn by Compose again: whatever the GPU drew is out of date)
                        ed.onSurface = false
                        bitmapsShown++
                        lastShownSeq = req.seq
                        noteRender(ed, req, bitmap.width, bitmap.height, engineMs, bitmapMs)
                        // zoomed in, the part on screen again, of this render (a draft's comes with the next)
                        if (!req.draft) requestDetail()
                        ed.histogram = histogram
                        ed.rendered = true
                        ed.showingCropView = req.crop
                        takePendingCrop(ed, req.seq)
                        if (!req.draft && !req.before && !req.crop && ed.adjusting == null) {
                            prepareFaces(e, ed)
                            prefetchNeighbours(e, ed, req.width, req.height)
                        }
                    }
                    .onFailure {
                        // (not a screen that froze: the render failed, and says so)
                        lastShownSeq = req.seq
                        takePendingCrop(ed, req.seq)
                        if (!req.draft) say(tr(R.string.msg_cant_show, ed.info.fileName, it.message.orEmpty()))
                    }
                ed.rendering = false
            }
        }
    }

    /** The photo whose faces were looked for ahead (once per photo). */
    private var facesReadied: ULong? = null

    /**
     * Once a photo is on screen, its faces found in the background (the AI, on the GPU when it can), once,
     * kept in the engine's memory only: the face tools and red eye then start at once.
     */
    private fun prepareFaces(e: Engine, ed: EditorState) {
        if (facesReadied == ed.photoId) return
        facesReadied = ed.photoId
        viewModelScope.launch(e.prefetch) { runCatching { e.session.prepareFaces() } }
    }

    /**
     * Once a photo is on screen, get its neighbours in grid order ready in the background (source
     * decoded, view rendered and cached), as the desktop does, so swiping to them is instant.
     */
    private fun prefetchNeighbours(e: Engine, ed: EditorState, width: Int, height: Int) {
        val i = photos.indexOfFirst { it.id == ed.photoId }
        if (i < 0) return
        for (n in listOfNotNull(photos.getOrNull(i + 1), photos.getOrNull(i - 1))) {
            if (!prefetched.add("${n.id}:${n.settingsHash}:${width}x$height")) continue
            viewModelScope.launch(e.prefetch) { runCatching { e.session.prefetchView(n.id, width.toUInt(), height.toUInt()) } }
        }
    }

    /** The library photo a swipe in the editor would open (+1 next, −1 previous), for its preview; none for a gallery photo. */
    fun neighbourInfo(step: Int): PhotoInfo? {
        val ed = editor ?: return null
        if (ed.device != null) return null
        val i = photos.indexOfFirst { it.id == ed.photoId }
        return if (i < 0) null else photos.getOrNull(i + step)
    }

    /** There's a photo a swipe that way would open (+1 next, −1 previous). */
    fun hasNeighbour(step: Int): Boolean {
        val ed = editor ?: return false
        val origin = ed.device
        if (origin != null) {
            val shown = shownDevicePhotos
            val i = shown.indexOfFirst { it.id == origin.photo.id }
            return i >= 0 && shown.getOrNull(i + step) != null
        }
        return neighbourInfo(step) != null
    }

    /** Swipe in the editor: the next (+1) or previous (−1) photo of the grid (of the gallery's, for a gallery photo). */
    fun showNeighbour(step: Int) {
        val ed = editor ?: return
        val origin = ed.device
        if (origin != null) {
            val shown = shownDevicePhotos
            val i = shown.indexOfFirst { it.id == origin.photo.id }
            val next = shown.getOrNull(i + step) ?: return
            if (i < 0 || importing) return
            if (ed.adjusting != null) {
                ed.adjusting = null
                engine?.let { e -> viewModelScope.launch { runCatching { e.command { endAdjustment() } } } }
            }
            openDevicePhoto(next)
            return
        }
        val i = photos.indexOfFirst { it.id == ed.photoId }
        if (i < 0) return
        val next = photos.getOrNull(i + step) ?: return
        val e = engine ?: return
        if (ed.adjusting != null) {
            ed.adjusting = null
            viewModelScope.launch { runCatching { e.command { endAdjustment() } } }
        }
        openEditor(next)
    }

    /** A main tool: opens it, or closes it when it is open (back to just the photo and the row). Crop is a mode. */
    fun selectTool(tool: MainTool) {
        val ed = editor ?: return
        if (ed.section == EditSection.PROFILES || ed.tool == MainTool.CROP) return
        ed.sub = null
        ed.pickingWb = false
        ed.targeting = null
        if (tool == MainTool.CROP) {
            ed.toolBeforeCrop = ed.tool
            ed.tool = tool
            markMode(ed)
            ed.zoom = 1f
            refreshCrop()
            requestView()
            return
        }
        if (tool == MainTool.MASKING) {
            ed.tool = if (ed.tool == tool) null else tool
            ed.maskPicker = null
            ed.rangePicker = null
            if (ed.tool == tool) {
                ed.maskSection = null
                ed.maskingMark = null
                ed.maskingEdited = false
                engine?.let { e -> viewModelScope.launch { runCatching { e.command { historyDepth() } }.onSuccess { ed.maskingMark = it } } }
                refreshMasks()
            }
            requestView()
            return
        }
        if (tool == MainTool.REMOVE) {
            ed.tool = if (ed.tool == tool) null else tool
            ed.selectedSpot = null
            if (ed.tool == tool) {
                ed.zoom = 1f
                refreshSpots()
            }
            requestView()
            return
        }
        ed.tool = if (ed.tool == tool) null else tool
    }

    /** Crop's tab: Aspect (the frame over the whole photo) or Geometry (the photo alone, as the reference's). */
    fun setCropTab(tab: String) {
        val ed = editor ?: return
        if (ed.cropTab == tab) return
        ed.cropTab = tab
        requestView()
    }

    private fun refreshCrop() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { cropFrame(ed.photoId) } }.onSuccess { ed.crop = it } }
    }

    private fun refreshSpots() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { Triple(spots(ed.photoId), selectedSpot(), viewGeometry(ed.photoId)) } }.onSuccess { (sp, sel, g) ->
                ed.spots = sp
                ed.selectedSpot = sel?.toInt()?.takeIf { it < sp.size }
                ed.geometry = g
            }
        }
    }

    /** Read the photo's masks again ([lastPart]: edit the edited mask's newest part). */
    internal fun refreshMasks(lastPart: Boolean = false) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { Triple(masks(ed.photoId), selectedMask(), viewGeometry(ed.photoId)) to historyDepth() } }.onSuccess { (t, depth) ->
                val (ms, sel, g) = t
                ed.maskingEdited = ed.maskingMark.let { it != null && it != depth }
                ed.masks = ms
                ed.selectedMask = sel?.takeIf { s -> ms.any { it.id == s } } ?: ms.firstOrNull()?.id
                ed.geometry = g
                if (ms.isEmpty() && ed.maskSection != null) ed.maskSection = null
                val parts = ms.firstOrNull { it.id == ed.selectedMask }?.components?.size ?: 0
                ed.maskPart = when {
                    lastPart -> (parts - 1).coerceAtLeast(0)
                    // the mask itself stays edited
                    ed.maskPart < 0 -> -1
                    else -> ed.maskPart.coerceIn(0, (parts - 1).coerceAtLeast(0))
                }
                refreshMaskThumbs(ed)
            }
        }
    }

    private var maskThumbRound = 0
    private val MASK_THUMB_EDGE = 104

    /** Render the masks' pictures again (the latest call's only), as the reference's column shows them. */
    private fun refreshMaskThumbs(ed: EditorState) {
        val e = engine ?: return
        val round = ++maskThumbRound
        val ids = ed.masks.map { it.id }
        viewModelScope.launch {
            val thumbs = withContext(e.looks) {
                ids.mapNotNull { id ->
                    if (round != maskThumbRound) return@withContext null
                    runCatching { e.session.renderMaskThumbnail(ed.photoId, id, MASK_THUMB_EDGE.toUInt()).toImageBitmap() }.getOrNull()?.let { id to it }
                }
            } ?: return@launch
            if (round == maskThumbRound && editor === ed) ed.maskThumbs = thumbs.toMap()
        }
    }

    /** Masking's round button: no masks yet, create one; else the photo's masks. */
    fun openMaskPicker() {
        val ed = editor ?: return
        ed.maskPicker = if (ed.masks.isEmpty()) "new" else "list"
    }

    /** A section of Masking's row: the edited mask's sliders of it (again: closed); no mask yet, create one. */
    fun selectMaskSection(section: String) {
        val ed = editor ?: return
        if (ed.selectedMask == null) {
            ed.maskPicker = "new"
            return
        }
        ed.maskSection = if (ed.maskSection == section) null else section
    }

    /** Edit mask [id] itself (its picture in the column; its parts are picked under it). */
    fun selectMask(id: UInt) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.selectedMask = id
        ed.maskPart = -1
        viewModelScope.launch {
            runCatching { e.command { execute("mask.select", JSONObject().put("id", id.toLong()).toString()) } }
            if (ed.showMaskOverlay) requestView()
        }
    }

    /** A shape of [kind] placed in the middle of the view (radial and linear; the others are painted or picked on the photo). */
    private fun shapeParams(ed: EditorState, kind: String): JSONObject {
        val toPhoto = ed.geometry?.let { Affine.of(it.toPhoto) }
        fun at(u: Double, v: Double): org.json.JSONArray {
            val (x, y) = toPhoto?.apply(u, v) ?: (u to v)
            return org.json.JSONArray().put(x).put(y)
        }
        val params = JSONObject().put("kind", kind)
        when (kind) {
            "radial" -> params.put("center", at(0.5, 0.5)).put("rx", 0.2).put("ry", 0.15)
            "linear" -> params.put("start", at(0.5, 0.25)).put("end", at(0.5, 0.6))
        }
        return params
    }

    /** A new mask of [kind] (brush, linear, radial, placed in the middle of the view; a colour or luminance range, picked next). */
    fun addMask(kind: String) {
        val ed = editor ?: return
        if (kind == "colorRange" || kind == "luminanceRange") return startRangeMask(kind, null)
        val params = shapeParams(ed, kind)
        ed.maskPicker = null
        ed.maskPart = 0
        edit(after = {
            refreshMasks()
            showNewMask(ed)
        }) { it.execute("mask.add", params.toString()) }
    }

    /** A part of [kind] added to the edited mask ([op] `add`) or taken from it (`subtract`); then it's the part edited. */
    fun addMaskPart(op: String, kind: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (kind == "colorRange" || kind == "luminanceRange") return startRangeMask(kind, op)
        val params = shapeParams(ed, kind).put("id", mask.toLong()).put("op", op)
        ed.maskPicker = null
        edit(after = {
            refreshMasks(lastPart = true)
            showNewMask(ed)
        }) { it.execute("mask.addComponent", params.toString()) }
    }

    /**
     * A new colour or luminance range mask ([op] null) or part (`add`, `subtract`), then its picker,
     * as the reference's: the part and what's picked for it are one step, the picker's Cancel takes
     * them back.
     */
    private fun startRangeMask(kind: String, op: String?) {
        val ed = editor ?: return
        val e = engine ?: return
        val params = JSONObject().put("kind", kind)
        // a luminance range starts as the whole scale (0 / 0 to 100 / 100), ranked: by rank in the
        // photo's own luminance (both as the reference's)
        if (kind == "luminanceRange") params.put("lo", 0.0).put("hi", 1.0).put("loFeather", 0.0).put("hiFeather", 0.0).put("ranked", true)
        // a colour range selects by hue first (lightness counting little), as the reference's
        if (kind == "colorRange") params.put("hueFirst", true)
        if (op != null) params.put("id", (ed.selectedMask ?: return).toLong()).put("op", op)
        ed.maskPicker = null
        viewModelScope.launch {
            runCatching {
                e.command {
                    val mark = historyDepth()
                    beginAdjustment(kindLabel(kind))
                    execute(if (op == null) "mask.add" else "mask.addComponent", params.toString())
                    Triple(mark, masks(ed.photoId), selectedMask() to viewGeometry(ed.photoId))
                }
            }.onSuccess { (mark, ms, sg) ->
                ed.masks = ms
                ed.geometry = sg.second
                val m = ms.firstOrNull { it.id == sg.first } ?: return@onSuccess
                val part = m.components.size - 1
                ed.selectedMask = m.id
                ed.maskPart = part
                // in the mode last used, as the reference's
                ed.rangePicker = RangePicker(kind, m.id, part, creating = true, mode = pickerMode, ring = null, area = null).also { it.mark = mark }
                requestView()
            }.onFailure { say(it.message) }
        }
    }

    /** The edited part's Pick: its picker again, at the point or over the area it last picked; Cancel puts it back as it was. */
    fun repickPart() {
        val ed = editor ?: return
        val e = engine ?: return
        val mask = ed.masks.firstOrNull { it.id == ed.selectedMask } ?: return
        val i = ed.maskPart
        val part = mask.components.getOrNull(i)?.takeIf { it.kind == "colorRange" || it.kind == "luminanceRange" } ?: return
        val picked = runCatching { JSONObject(part.shape).optJSONArray("picked") }.getOrNull()
        val pts = (0 until (picked?.length() ?: 0)).mapNotNull { k -> picked?.optJSONObject(k)?.let { it.optDouble("x") to it.optDouble("y") } }
        val area = pts.takeIf { it.size == 2 }?.let { listOf(it[0].first, it[0].second, it[1].first, it[1].second) }
        // an area's ring (should the mode change) is in its middle
        val ring = area?.let { ((it[0] + it[2]) / 2) to ((it[1] + it[3]) / 2) } ?: pts.firstOrNull()
        val picker = RangePicker(part.kind, mask.id, i, creating = false, mode = if (area != null) "area" else "point", ring = ring, area = area)
        ed.rangePicker = picker
        ed.maskSection = null
        viewModelScope.launch {
            runCatching {
                e.command {
                    val mark = historyDepth()
                    beginAdjustment(kindLabel(part.kind))
                    mark
                }
            }.onSuccess { picker.mark = it }
        }
        showNewMask(ed)
    }

    /** The range picker's Mode last chosen (`point` or `area`): a new picker opens in it, as the reference's. */
    private var pickerMode = prefs.getString("pickerMode", "point") ?: "point"

    /** The picker's Mode: the ring (`point`) or an area (`area`); kept for the next picker. */
    fun setPickerMode(mode: String) {
        val p = editor?.rangePicker ?: return
        p.mode = mode
        pickerMode = mode
        prefs.edit().putString("pickerMode", mode).apply()
    }

    private var pickBusy = false
    private var pickPending: JSONObject? = null

    /** The ring moved to [x], [y] of the photo: it samples there (the latest place only while one is under way). */
    fun pickAt(x: Double, y: Double) {
        val p = editor?.rangePicker ?: return
        p.ring = x to y
        samplePicked(JSONObject().put("x", x).put("y", y))
    }

    /** An area dragged on the photo, corners [x0], [y0] and [x1], [y1]: it samples its colours (or lightnesses). */
    fun pickArea(x0: Double, y0: Double, x1: Double, y1: Double) {
        val p = editor?.rangePicker ?: return
        p.area = listOf(x0, y0, x1, y1)
        p.ring = ((x0 + x1) / 2) to ((y0 + y1) / 2)
        samplePicked(JSONObject().put("x0", x0).put("y0", y0).put("x1", x1).put("y1", y1))
    }

    private fun samplePicked(at: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        val p = ed.rangePicker ?: return
        if (pickBusy) {
            pickPending = at
            return
        }
        pickBusy = true
        val params = JSONObject(at.toString()).put("id", p.mask.toLong()).put("component", p.part)
        val command = if (p.color) "mask.sampleColor" else "mask.sampleLuminance"
        viewModelScope.launch {
            val r = runCatching { e.command { execute(command, params.toString()); masks(ed.photoId) } }
            pickBusy = false
            r.onSuccess { ms ->
                if (ed.rangePicker !== p) return@onSuccess
                ed.masks = ms
                ed.liveStops = null
                p.sampled = true
                // the mask shows as it's picked, as the reference's
                if (!ed.showMaskOverlay) ed.showMaskOverlay = true
                requestView(draft = true)
            }
            pickPending?.let {
                pickPending = null
                samplePicked(it)
            }
        }
    }

    /** The ring let go: the photo at its full size. */
    fun pickDone() = requestView()

    /** The picker's Refine (`refine`) moving. */
    fun pickerShapeValue(key: String, value: Double) {
        val ed = editor ?: return
        val p = ed.rangePicker ?: return
        val mask = ed.masks.firstOrNull { it.id == p.mask } ?: return
        ed.liveShape = ed.liveShape + (key to value)
        val shape = partShape(mask, p.part).put(key, value)
        sendPickerShape(p, shape)
    }

    /** The picker's luminance range moving: its four lightnesses. */
    fun pickerStops(stops: List<Double>) {
        val ed = editor ?: return
        val p = ed.rangePicker ?: return
        val mask = ed.masks.firstOrNull { it.id == p.mask } ?: return
        ed.liveStops = stops
        sendPickerShape(p, luminanceShape(partShape(mask, p.part), stops))
    }

    private fun sendPickerShape(p: RangePicker, shape: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        val params = JSONObject().put("id", p.mask.toLong()).put("component", p.part).put("shape", shape).toString()
        viewModelScope.launch {
            runCatching { e.command { execute("mask.update", params); masks(ed.photoId) } }.onSuccess { ms ->
                if (ed.rangePicker === p) ed.masks = ms
                requestView(draft = true)
            }
        }
    }

    /** A picker's slider let go: the photo at its full size, the values the engine's. */
    fun pickerSliderDone() {
        val ed = editor ?: return
        ed.liveShape = emptyMap()
        ed.liveStops = null
        requestView()
    }

    /** The picker's Apply: what was picked is one step; the part stays edited (the masks' pictures follow). */
    fun applyRangePicker() {
        val ed = editor ?: return
        val e = engine ?: return
        val p = ed.rangePicker?.takeIf { it.sampled } ?: return
        ed.rangePicker = null
        ed.liveShape = emptyMap()
        ed.liveStops = null
        ed.maskPart = p.part
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            refreshMasks()
            requestView()
        }
    }

    /** The picker's Cancel: a part it made goes (its mask too, if it was the first), one picked again is put back. */
    fun cancelRangePicker() {
        val ed = editor ?: return
        val p = ed.rangePicker ?: return
        ed.rangePicker = null
        ed.liveShape = emptyMap()
        ed.liveStops = null
        val mark = p.mark
        if (p.creating) ed.maskPart = (p.part - 1).coerceAtLeast(0)
        edit(after = { refreshMasks() }) { if (mark != null) it.discardTo(mark) else it.endAdjustment() }
    }

    /** Edit part [i] of the edited mask (its handles on the photo, its tools on the bar). */
    fun selectMaskPart(i: Int) {
        val ed = editor ?: return
        ed.maskPart = i
    }

    /** A part's `invert`, `hide` (again: show) or `delete` (the last one takes its mask with it): one step. */
    fun partCommand(i: Int, action: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (action == "delete") ed.maskPart = (i - 1).coerceAtLeast(0)
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", action)
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Part [i]'s copy, named [name], just above it (the newer) and edited next. */
    fun duplicatePart(i: Int, name: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", "duplicate").put("name", name)
        ed.maskPart = i + 1
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Part [i] adding to its mask or subtracting from it ([op] `add`, `subtract`). */
    fun partOp(i: Int, op: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", "op").put("op", op)
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Part [i]'s new name (a blank one is ignored). */
    fun renamePart(i: Int, name: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (name.isBlank()) return
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", "rename").put("name", name.trim())
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Masking's Cancel (its mode's X): with changes since it opened, asks first, as the reference's; else it just closes. */
    fun cancelMasking() {
        val ed = editor ?: return
        val e = engine ?: return
        val mark = ed.maskingMark ?: return closeMasking(ed)
        viewModelScope.launch {
            runCatching { e.command { historyDepth() } }.onSuccess { depth ->
                ed.discardMasking = depth != mark
                if (depth == mark) closeMasking(ed)
            }
        }
    }

    /** The discard question's Discard changes: every step since Masking opened, taken back for good, and Masking closed. */
    fun discardMaskingChanges() {
        val ed = editor ?: return
        ed.discardMasking = false
        val mark = ed.maskingMark
        closeMasking(ed)
        if (mark != null) edit(after = ::refreshToolState) { s -> s.discardTo(mark) }
    }

    /** Masking's Apply (its mode's ✓): its changes kept, Masking closed. */
    fun applyMasking() {
        val ed = editor ?: return
        closeMasking(ed)
    }

    private fun closeMasking(ed: EditorState) {
        if (ed.tool != MainTool.MASKING) return
        ed.maskingEdited = false
        ed.rangePicker = null
        ed.maskPicker = null
        ed.maskSection = null
        ed.maskingMark = null
        ed.tool = null
        requestView()
    }

    /** A command on the edited mask (`mask.invert`, `mask.duplicate`, `mask.delete`). */
    fun maskCommand(id: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (id == "mask.delete") {
            ed.selectedMask = null
            ed.maskSection = null
        }
        edit(after = { refreshMasks() }) { it.execute(id, JSONObject().put("id", mask.toLong()).toString()) }
    }

    /** The edited mask's new name (its menu's Rename); a blank one is ignored. */
    fun renameMask(name: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (name.isBlank()) return
        edit(after = { refreshMasks() }) { it.execute("mask.rename", JSONObject().put("id", mask.toLong()).put("name", name.trim()).toString()) }
    }

    /** The edited mask's effect hidden, or shown again (its menu's Hide and Show). */
    fun toggleMaskVisible() = maskCommand("mask.visible")

    /** A copy of the edited mask that selects the rest of the photo, edited next (its menu's Duplicate and invert). */
    fun duplicateInvertedMask() {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        edit(after = { refreshMasks() }) { it.execute("mask.duplicate", JSONObject().put("id", mask.toLong()).put("invert", true).toString()) }
    }

    private fun beginMaskChange() {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting == "mask") return
        ed.adjusting = "mask"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Mask") } } }
    }

    private fun endMaskChange(after: () -> Unit) {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting != "mask") return after()
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            refreshMasks()
            after()
            requestView()
        }
    }

    /** A local slider moving: [key] of the edited mask (`exposure`…) to [value]. */
    fun setLocal(key: String, value: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        val mask = ed.selectedMask ?: return
        ed.liveLocal = ed.liveLocal + (key to value)
        // the overlay goes as an adjustment begins, unless it's shown always (the reference's)
        if (ed.showMaskOverlay && !maskOverlayAlways) ed.showMaskOverlay = false
        beginMaskChange()
        val params = JSONObject().put("id", mask.toLong()).put("values", JSONObject().put(key, value)).toString()
        viewModelScope.launch {
            runCatching { e.command { execute("mask.adjust", params) } }.onSuccess { requestView(draft = true) }
        }
    }

    fun localDone() = endMaskChange { editor?.liveLocal = emptyMap() }

    /** The edited mask's shape with [key] (`feather`, `refine`, `lo`, `hi`) at [value]. */
    fun setShapeValue(key: String, value: Double) {
        val ed = editor ?: return
        val mask = ed.masks.firstOrNull { it.id == ed.selectedMask } ?: return
        ed.liveShape = ed.liveShape + (key to value)
        val shape = partShape(mask, ed.maskPart)
        ed.liveShape.forEach { (k, v) -> shape.put(k, v) }
        beginMaskChange()
        sendShape(shape)
    }

    fun shapeDone() = endMaskChange { editor?.liveShape = emptyMap() }

    fun beginShapeDrag() = beginMaskChange()

    /** A radial's or linear's handle moving: the whole new shape. */
    fun dragShape(shape: JSONObject) {
        val ed = editor ?: return
        ed.liveShapeJson = shape.toString()
        sendShape(shape)
    }

    fun endShapeDrag() = endMaskChange { editor?.liveShapeJson = null }

    private fun sendShape(shape: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        val mask = ed.selectedMask ?: return
        val params = JSONObject().put("id", mask.toLong()).put("component", ed.maskPart).put("shape", shape).toString()
        viewModelScope.launch {
            runCatching { e.command { execute("mask.update", params) } }.onSuccess { requestView(draft = true) }
        }
    }

    /** A brush stroke over [points] (the photo's 0–1): painting into the mask, or erasing. */
    fun brushStroke(points: List<Pair<Double, Double>>) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (points.isEmpty()) return
        val params = JSONObject()
            .put("id", mask.toLong())
            .put("points", org.json.JSONArray(points.map { (x, y) -> org.json.JSONArray().put(x).put(y) }))
            .put("size", ed.maskBrushSize.toDouble())
            .put("feather", ed.maskBrushFeather.toDouble())
            .put("flow", ed.maskBrushFlow.toDouble())
            .put("erase", ed.maskErase)
            // painted as the reference's brush: the feather spreads past the radius, flow builds up
            .put("spread", true)
        edit(after = { refreshMasks() }) { it.execute("mask.brushStroke", params.toString()) }
    }

    /**
     * The masking options, as the reference's, kept between launches: the mask overlay shown always
     * (else it shows for a new mask and goes as an adjustment begins), its mode (`color`, `colorOnBw`,
     * `imageOnBw`, `imageOnBlack`, `imageOnWhite`, `whiteOnBlack`), colour (`0xRRGGBB`) and opacity
     * (0..100); and the tool overlay (a shape's lines and handles) shown always, else while a finger is
     * on the photo.
     */
    var maskOverlayAlways by mutableStateOf(prefs.getBoolean("maskOverlayAlways", false))
        private set
    var maskOverlayMode by mutableStateOf(prefs.getString("maskOverlayMode", "color") ?: "color")
        private set
    var maskOverlayColor by mutableStateOf(prefs.getInt("maskOverlayColor", 0xFF0000))
        private set
    var maskOverlayOpacity by mutableStateOf(prefs.getInt("maskOverlayOpacity", 50))
        private set
    var toolOverlayAlways by mutableStateOf(prefs.getBoolean("toolOverlayAlways", true))
        private set

    fun setMaskOptions(
        always: Boolean = maskOverlayAlways,
        mode: String = maskOverlayMode,
        color: Int = maskOverlayColor,
        opacity: Int = maskOverlayOpacity,
        tools: Boolean = toolOverlayAlways,
    ) {
        maskOverlayAlways = always
        maskOverlayMode = mode
        maskOverlayColor = color
        maskOverlayOpacity = opacity.coerceIn(0, 100)
        toolOverlayAlways = tools
        prefs.edit().putBoolean("maskOverlayAlways", always).putString("maskOverlayMode", mode).putInt("maskOverlayColor", color)
            .putInt("maskOverlayOpacity", maskOverlayOpacity).putBoolean("toolOverlayAlways", tools).apply()
        val ed = editor ?: return
        // shown always: on now; a change of look shows itself
        if (always) ed.showMaskOverlay = true
        if (ed.showMaskOverlay) requestView()
    }

    /** The mask overlay for a new mask or part (the reference's), unless it's hidden for good by the toggle. */
    private fun showNewMask(ed: EditorState) {
        if (!ed.showMaskOverlay) {
            ed.showMaskOverlay = true
            requestView()
        }
    }

    /** The mask tinted over the photo, or not. */
    fun toggleMaskOverlay() {
        val ed = editor ?: return
        ed.showMaskOverlay = !ed.showMaskOverlay
        requestView()
    }

    // ------------------------------------------------------------------ targeted adjustment

    /** Targeted adjustment on or off ([target]: `curve`, `hue`, `sat`, `lum`; null: off). */
    fun setTargeting(target: String?) {
        val ed = editor ?: return
        ed.targeting = target
        // the view ↔ photo map, for where the finger is
        if (target != null) engine?.let { e -> viewModelScope.launch { runCatching { e.command { viewGeometry(ed.photoId) } }.onSuccess { ed.geometry = it } } }
    }

    /** A finger on the photo for targeted adjustment: what it does until it lifts is one step. */
    fun beginTargeted() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "targeted"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Targeted Adjustment") } } }
    }

    /** [delta] slider units (point curves: output levels) at [x], [y] of the view (0–1). */
    fun targeted(x: Float, y: Float, delta: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        val target = ed.targeting ?: return
        val (px, py) = ed.geometry?.let { g -> Affine.of(g.toPhoto)?.apply(x.toDouble(), y.toDouble()) } ?: (x.toDouble() to y.toDouble())
        val params = JSONObject().put("target", target).put("x", px).put("y", py).put("delta", delta)
        if (target == "curve" && ed.curveChannel != "parametric") params.put("channel", ed.curveChannel)
        viewModelScope.launch {
            runCatching { e.command { execute("develop.targeted", params.toString()) } }.onSuccess { r ->
                // the sliders follow
                runCatching { JSONObject(r) }.getOrNull()?.let { changed ->
                    ed.controls = ed.controls.map { c -> if (changed.has(c.id)) c.copy(value = changed.optDouble(c.id, c.value)) else c }
                    // Mix shows the colour the finger moves most
                    val band = changed.keys().asSequence().filter { it.startsWith("mixer.") }.maxByOrNull { abs(changed.optDouble(it, 0.0)) }?.split('.')?.getOrNull(1)
                    bandIds.indexOf(band).takeIf { it >= 0 }?.let { ed.mixerBand = it }
                }
                if (target == "curve") refreshCurve()
                requestView(draft = true)
            }
        }
    }

    fun endTargeted() {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting != "targeted") return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            if (ed.targeting == "curve") refreshCurve()
            requestView()
        }
    }

    // ------------------------------------------------------------------ grading wheels

    /** A finger on a grading wheel: what it does until it lifts is one step. */
    fun beginWheel(range: String) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "grading"
        val label = range.replaceFirstChar { it.uppercase() } + " Grading"
        viewModelScope.launch { runCatching { e.command { beginAdjustment(label) } } }
    }

    /** A grading wheel's point: [range]'s hue (degrees) and saturation (0–100) together. */
    fun dragWheel(range: String, hue: Double, sat: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        val values = mapOf("grading.$range.hue" to hue, "grading.$range.sat" to sat)
        ed.controls = ed.controls.map { c -> values[c.id]?.let { c.copy(value = it) } ?: c }
        val params = JSONObject().put("values", JSONObject(values)).toString()
        viewModelScope.launch { runCatching { e.command { execute("develop.set", params) } }.onSuccess { requestView(draft = true) } }
    }

    fun endWheel() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            requestView()
        }
    }

    // ------------------------------------------------------------------ curve

    /** Light › Curve: the curves over the photo, their channels and presets in the panel. */
    fun openCurve() {
        val ed = editor ?: return
        ed.sub = "curve"
        refreshCurve()
    }

    private fun refreshCurve() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { toneCurve(ed.photoId) } }.onSuccess { ed.curve = it } }
    }

    fun setCurveChannel(channel: String) {
        editor?.curveChannel = channel
    }

    /** A finger takes the curve: what it does until it lifts is one step. */
    fun beginCurveDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "curve"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Tone Curve") } } }
    }

    /** The open channel's points while a finger moves one. */
    fun dragCurve(points: List<Pair<Double, Double>>) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.liveCurve = points
        val params = curveParams(ed.curveChannel, points)
        viewModelScope.launch { runCatching { e.command { execute("develop.curve", params) } }.onSuccess { requestView(draft = true) } }
    }

    fun endCurveDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) to toneCurve(ed.photoId) } }.onSuccess { (snap, curve) ->
                ed.update(snap)
                ed.curve = curve
            }
            ed.liveCurve = null
            requestView()
        }
    }

    /** The open channel's points set at once (a point added or taken away): one step. */
    fun setCurvePoints(points: List<Pair<Double, Double>>) {
        val ed = editor ?: return
        val params = curveParams(ed.curveChannel, points)
        edit(after = ::refreshCurve) { it.execute("develop.curve", params) }
    }

    /** A point-curve preset on all four point curves (the parametric curve stays). */
    fun applyCurvePreset(name: String) = edit(after = ::refreshCurve) { it.execute("curve.applyPreset", JSONObject().put("name", name).toString()) }

    /** The open channel back to a straight line (the parametric one: its regions and splits back to theirs). */
    fun resetCurveChannel() {
        val ed = editor ?: return
        val channel = ed.curveChannel
        edit(after = ::refreshCurve) { it.execute("curve.reset", JSONObject().put("channel", channel).toString()) }
    }

    private fun curveParams(channel: String, points: List<Pair<Double, Double>>) =
        JSONObject().put("channel", channel).put("points", JSONArray(points.map { (x, y) -> JSONArray().put(x).put(y) })).toString()

    // ------------------------------------------------------------------ actions

    /** An action of Actions' row: Auto and Fix angle apply at once (one step each), Rate opens its panel (again: closes it). */
    fun runAction(a: QuickAction) {
        val ed = editor ?: return
        when (a) {
            QuickAction.AUTO -> edit(after = { say(tr(R.string.auto_settings_applied)) }) { it.execute("develop.auto", "{}") }
            // Upright's automatic correction, cropped to leave no blank corners: one step
            QuickAction.FIX_ANGLE -> edit(after = { say(tr(R.string.angle_fixed)) }) { s ->
                s.beginAdjustment("Fix Angle")
                try {
                    s.execute("geometry.upright", JSONObject().put("mode", "auto").toString())
                    s.execute("develop.merge", JSONObject().put("settings", JSONObject().put("geometry", JSONObject().put("constrain_crop", true))).toString())
                } finally {
                    s.endAdjustment()
                }
            }
        }
    }

    /** Crop › Geometry's switch: crop the corners an Upright or transform leaves blank (one step Cancel takes back). */
    fun setConstrainCrop(on: Boolean) =
        cropCommand("develop.merge", JSONObject().put("settings", JSONObject().put("geometry", JSONObject().put("constrain_crop", on))).put("label", "Constrain Crop"))

    /** A spot over [points] (the photo's 0–1): one point a round spot, more a brushed path. */
    fun addSpot(points: List<Pair<Double, Double>>) {
        val ed = editor ?: return
        if (points.isEmpty()) return
        val params = JSONObject()
            .put("mode", ed.removeMode)
            .put("points", JSONArray(points.map { (x, y) -> JSONArray().put(x).put(y) }))
            .put("size", ed.brushSize.toDouble())
            .put("feather", ed.brushFeather.toDouble())
            .put("opacity", ed.brushOpacity.toDouble())
        edit(after = { refreshSpots() }) { it.execute("spot.add", params.toString()) }
    }

    /** Pick spot [index]: the panel's sliders become its settings. */
    fun selectSpot(index: Int) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.selectedSpot = index
        ed.spots.getOrNull(index)?.let {
            ed.brushSize = it.size.toFloat()
            ed.brushFeather = it.feather.toFloat()
            ed.brushOpacity = it.opacity.toFloat()
        }
        viewModelScope.launch { runCatching { e.command { execute("spot.select", JSONObject().put("index", index).toString()) } } }
    }

    /** The picked spot moved by [dx], [dy] (the photo's 0–1); its source goes along (one step). */
    fun moveSpot(dx: Double, dy: Double) = updateSpot(JSONObject().put("move", JSONArray().put(dx).put(dy)))

    /** The picked spot's source moved by [dx], [dy] (one step). */
    fun moveSpotSource(dx: Double, dy: Double) = updateSpot(JSONObject().put("moveSource", JSONArray().put(dx).put(dy)))

    private fun updateSpot(params: JSONObject) {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        edit(after = { refreshSpots() }) { it.execute("spot.update", params.put("index", i).toString()) }
    }

    /** The spot menu's new source: the engine's next-best source for the picked spot (one step). */
    fun newSpotSource() {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        edit(after = { refreshSpots() }) { it.execute("spot.refreshSource", JSONObject().put("index", i).toString()) }
    }

    fun deleteSpot() {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        ed.selectedSpot = null
        edit(after = { refreshSpots() }) { it.execute("spot.delete", JSONObject().put("index", i).toString()) }
    }

    /** Remove, heal or clone: for the picked spot, else for the next ones. */
    fun setRemoveMode(mode: String) {
        val ed = editor ?: return
        val i = ed.selectedSpot
        if (i == null) {
            ed.removeMode = mode
            return
        }
        edit(after = { refreshSpots() }) { it.execute("spot.update", JSONObject().put("index", i).put("mode", mode).toString()) }
    }

    /** Read Guided Upright's guides again (after a change, on opening Geometry). */
    fun refreshGuides() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { uprightGuides(ed.photoId) } }.onSuccess { if (editor === ed) ed.guides = it } }
    }

    /** Guided Upright: the mode, which shows the photo without its crop to draw on (or back off). */
    fun setGuided(on: Boolean) {
        val mode = JSONObject().put("mode", if (on) "guided" else "off").toString()
        edit(after = {
            refreshCrop()
            refreshGuides()
        }) { it.execute("geometry.upright", mode) }
    }

    /** A guide drawn on the crop view from [a] to [b] (normalized): the fifth drops the oldest (one step). */
    fun addGuide(a: Pair<Double, Double>, b: Pair<Double, Double>) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            val ends = runCatching { e.command { guidePoint(ed.photoId, a.first, a.second) to guidePoint(ed.photoId, b.first, b.second) } }.getOrNull() ?: return@launch
            val (p, q) = ends
            if (p.size != 2 || q.size != 2) return@launch
            val guide = JSONArray().put(JSONArray().put(p[0]).put(p[1]).put(q[0]).put(q[1]))
            val params = JSONObject().put("guides", guide).put("add", true).toString()
            edit(after = {
                refreshCrop()
                refreshGuides()
            }) { it.execute("geometry.guides", params) }
        }
    }

    /** Guided Upright's Clear: no guides (one step). */
    fun clearGuides() {
        val params = JSONObject().put("guides", JSONArray()).toString()
        edit(after = {
            refreshCrop()
            refreshGuides()
        }) { it.execute("geometry.guides", params) }
    }

    /** The brush's size (of the long edge), feather or opacity while a slider moves. */
    fun setBrush(size: Float? = null, feather: Float? = null, opacity: Float? = null) {
        val ed = editor ?: return
        size?.let { ed.brushSize = it.coerceIn(0.002f, 0.1f) }
        feather?.let { ed.brushFeather = it }
        opacity?.let { ed.brushOpacity = it }
    }

    /** A brush slider let go: the picked spot takes its settings (one step). */
    fun brushDone() {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        val params = JSONObject().put("index", i).put("size", ed.brushSize.toDouble()).put("feather", ed.brushFeather.toDouble()).put("opacity", ed.brushOpacity.toDouble())
        edit(after = { refreshSpots() }) { it.execute("spot.update", params.toString()) }
    }

    /** Leave Crop keeping what it did, back to the tool open before it. */
    fun applyCrop() {
        val ed = editor ?: return
        leaveCrop(ed)
        ed.modeMark = null
        requestView()
    }

    /** Leave Crop taking back everything done in it, back to the tool open before it. */
    fun cancelCrop() {
        val ed = editor ?: return
        leaveCrop(ed)
        // taken back for good: Redo doesn't bring a cancelled crop back
        discardMode(ed)
    }

    private fun leaveCrop(ed: EditorState) {
        ed.tool = ed.toolBeforeCrop
        ed.toolBeforeCrop = null
        ed.crop = null
        ed.pendingCrop = null
        when (ed.tool) {
            MainTool.MASKING -> refreshMasks()
            MainTool.REMOVE -> refreshSpots()
            else -> {}
        }
    }

    /** A crop command (`crop.reset`, `photo.rotateLeft`…) on the photo: one step Cancel can take back. */
    fun cropCommand(id: String, params: JSONObject = JSONObject(), photo: Boolean = false) {
        val ed = editor ?: return
        if (photo) params.put("ids", JSONArray().put(ed.photoId.toLong()))
        // a turn, flip or Upright changes the picture under the frame: the new frame waits for it
        if (!photo && id != "geometry.upright") {
            edit(after = { refreshCrop() }) { it.execute(id, params.toString()) }
            return
        }
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute(id, params.toString()); snapshot(ed.photoId) to cropFrame(ed.photoId) } }
                .onSuccess { (snap, frame) ->
                    ed.update(snap)
                    requestView()
                    if (ed.tool == MainTool.CROP) {
                        ed.pendingCrop = frame
                        ed.pendingCropSeq = requestSeq
                    }
                }
                .onFailure { say(it.message) }
        }
    }

    /** The waiting crop frame, once the render it waits for (request [seq] or later) is in. */
    private fun takePendingCrop(ed: EditorState, seq: Long) {
        val frame = ed.pendingCrop ?: return
        if (seq < ed.pendingCropSeq) return
        ed.pendingCrop = null
        if (ed.tool == MainTool.CROP) ed.crop = frame
    }

    /** [level]: straighten back to 0° too (the Original tile, as the reference's). */
    fun setCropAspect(aspect: String, level: Boolean = false) {
        editor?.cropFormat = null
        cropCommand("crop.aspect", JSONObject().put("aspect", aspect).put("level", level))
    }

    /** A social format's shape, the way round it has (a story is upright on any photo). */
    fun setCropFormat(format: CropFormat) {
        editor?.cropFormat = format.id
        cropCommand("crop.aspect", JSONObject().put("aspect", JSONArray().put(format.w).put(format.h)).put("asGiven", true))
    }

    /** A finger takes a crop handle: what it does until it lifts is one step. */
    fun beginCropDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "crop"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Crop") } } }
    }

    /** The crop while a handle moves ([rect]: `x0, y0, x1, y1` in the straightened frame). */
    fun dragCrop(rect: DoubleArray) {
        val e = engine ?: return
        val params = JSONObject().put("rect", JSONArray(rect.toList())).toString()
        viewModelScope.launch { runCatching { e.command { execute("crop.set", params) } } }
    }

    fun endCropDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) to cropFrame(ed.photoId) } }.onSuccess { (snap, frame) ->
                ed.update(snap)
                ed.crop = frame
            }
        }
    }

    /** An Edit section: Auto applies at once, Profiles opens its mode, the others their panel (again: closes it). */
    fun selectSection(section: EditSection) {
        val ed = editor ?: return
        ed.sub = null
        ed.pickingWb = false
        ed.targeting = null
        when (section) {
            EditSection.AUTO -> edit(after = { say(tr(R.string.auto_settings_applied)) }) { it.execute("develop.auto", "{}") }
            EditSection.PROFILES -> {
                ed.profileFrom = ed.state?.profile ?: "lc.color"
                ed.section = section
                markMode(ed)
            }
            else -> ed.section = if (ed.section == section) null else section
        }
    }

    /** Leave Profiles keeping the profile chosen. */
    fun applyProfiles() {
        val ed = editor ?: return
        ed.profileFrom = null
        ed.section = null
        ed.modeMark = null
    }

    /** Leave Profiles going back to the profile it started with (the profiles tried are taken back for good). */
    fun cancelProfiles() {
        val ed = editor ?: return
        ed.profileFrom = null
        ed.section = null
        discardMode(ed)
    }

    /** Note where the history is as a mode (Crop, Profiles) opens, for its Cancel. */
    private fun markMode(ed: EditorState) {
        val e = engine ?: return
        ed.modeMark = null
        // queued before any of the mode's own commands, so it is read first
        viewModelScope.launch { runCatching { e.command { historyDepth() } }.onSuccess { ed.modeMark = it } }
    }

    /** A mode's Cancel: every step since it opened, taken back for good (not left on Redo). */
    private fun discardMode(ed: EditorState) {
        val mark = ed.modeMark
        ed.modeMark = null
        if (mark == null) {
            requestView()
            return
        }
        edit(after = ::refreshToolState) { s -> s.discardTo(mark) }
    }

    fun toggleBlackAndWhite() = edit { it.execute("develop.treatment", "{}") }

    /** Settings were copied (the editor's Paste Settings can be used). */
    var hasCopiedSettings by mutableStateOf(false)
        private set

    /** Copy Settings: the edited photo's settings [groups] (the chosen ones are kept for next time). */
    fun copySettings(groups: Set<String> = copyGroups) {
        copyGroups = groups
        edit(render = false, after = {
            hasCopiedSettings = true
            say(tr(R.string.settings_copied))
        }) { it.execute("develop.copy", JSONObject().put("groups", JSONArray(groups.toList())).toString()) }
    }

    fun pasteSettings() = edit(after = ::refreshToolState) { it.execute("develop.paste", "{}") }

    /** The edited photo's versions, newest first (Versions). */
    var versions by mutableStateOf<List<VersionInfo>>(emptyList())
        private set

    fun loadVersions() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("photo.inspect", JSONObject().put("id", ed.photoId.toLong()).toString()) } }
                .onSuccess { if (editor === ed) versions = parseVersions(it) }
                .onFailure { say(it.message) }
        }
    }

    private fun versionCommand(command: String, params: JSONObject, render: Boolean = false, after: (() -> Unit)? = null) =
        edit(render = render, after = {
            loadVersions()
            after?.invoke()
        }) { it.execute(command, params.toString()) }

    fun createVersion(name: String) = versionCommand("version.create", JSONObject().put("name", name.trim().ifEmpty { tr(R.string.version) })) { say(tr(R.string.version_created)) }

    /** The edited photo's settings become version [index]'s (one undo step). */
    fun restoreVersion(index: Int) = versionCommand("version.restore", JSONObject().put("index", index), render = true)

    fun renameVersion(index: Int, name: String) {
        if (name.isBlank()) return
        versionCommand("version.rename", JSONObject().put("index", index).put("name", name.trim()))
    }

    fun updateVersion(index: Int) = versionCommand("version.update", JSONObject().put("index", index)) { say(tr(R.string.version_updated)) }

    fun deleteVersion(index: Int) = versionCommand("version.delete", JSONObject().put("index", index))

    /** Versions' Delete: all autosaves ([auto]) or all named versions, as one undo step each. */
    fun deleteVersions(auto: Boolean) {
        // from the last, so the earlier indexes stay right
        val doomed = versions.filter { it.auto == auto }.map { it.index }.sortedDescending()
        if (doomed.isEmpty()) return
        edit(render = false, after = { loadVersions() }) { s -> doomed.forEach { i -> s.execute("version.delete", JSONObject().put("index", i).toString()) } }
    }

    /** The edited photo with whole develop [settings] (a version's), long edge [edge]. */
    suspend fun settingsPreview(settings: String, edge: Int): ImageBitmap? {
        val ed = editor ?: return null
        val e = engine ?: return null
        return withContext(e.looks) {
            runCatching { e.session.renderResetThumbnail(ed.photoId, "import", settings, edge.toUInt()).toImageBitmap() }.getOrNull()
        }
    }

    /** The settings groups the edited photo has changed (Copy Settings' "Modified"). */
    suspend fun modifiedGroups(): Set<String> {
        val ed = editor ?: return emptySet()
        val e = engine ?: return emptySet()
        return withContext(e.looks) { runCatching { e.session.modifiedGroups(ed.photoId).toSet() }.getOrDefault(emptySet()) }
    }

    /** The groups Copy Settings chose last (the engine's default ones at first). */
    var copyGroups by mutableStateOf(defaultSettingsGroups)
        private set

    /** Apply from previous: [basics] the previous photo's basic adjustments only (white balance, tone, presence), else all it copies. */
    fun applyFromPrevious(basics: Boolean = false) = edit(after = ::refreshToolState) {
        it.execute("develop.pastePrevious", if (basics) JSONObject().put("groups", JSONArray(BASIC_GROUPS)).toString() else "{}")
    }

    /** The edited photo with Apply from previous's [basics] or all applied (null: no previous photo). */
    suspend fun previousPreview(basics: Boolean): ImageBitmap? {
        val ed = editor ?: return null
        val e = engine ?: return null
        return withContext(e.looks) {
            runCatching { e.session.renderPreviousThumbnail(ed.photoId, if (basics) BASIC_GROUPS else emptyList(), CHOICE_EDGE.toUInt()).toImageBitmap() }.getOrNull()
        }
    }

    /**
     * Reset, as the reference offers it: [to] `adjustments` (the edits, keeping the crop), `all`, `import`
     * (as the photo came in) or `open` (as the editor opened it). One undo step.
     */
    fun resetTo(to: String) {
        val ed = editor ?: return
        if (to == "open") {
            val settings = ed.openSettings ?: return
            edit(after = ::refreshToolState) { it.execute("develop.merge", JSONObject().put("settings", JSONObject(settings)).put("label", "Reset to Open").toString()) }
        } else {
            // the open tool's masks, spots or crop follow (Reset takes them too)
            edit(after = ::refreshToolState) { it.execute("develop.reset", JSONObject().put("to", if (to == "all") "default" else to).toString()) }
        }
    }

    /** The edited photo as Reset's choice [to] would leave it. */
    suspend fun resetPreview(to: String): ImageBitmap? {
        val ed = editor ?: return null
        val e = engine ?: return null
        val settings = if (to == "open") ed.openSettings ?: return null else null
        return withContext(e.looks) {
            runCatching { e.session.renderResetThumbnail(ed.photoId, if (to == "all") "default" else to, settings, CHOICE_EDGE.toUInt()).toImageBitmap() }.getOrNull()
        }
    }

    /** Save the photo's settings [groups] as the user's preset [name] in preset group [group]. */
    fun createPreset(name: String, group: String = "User Presets", groups: Set<String> = defaultSettingsGroups) {
        val e = engine ?: return
        if (name.isBlank()) return
        edit(render = false, after = {
            viewModelScope.launch { runCatching { e.command { presets() } }.onSuccess { presets = it } }
            say(tr(R.string.msg_preset_created, name.trim()))
        }) { it.execute("preset.create", JSONObject().put("name", name.trim()).put("group", group).put("groups", JSONArray(groups.toList())).toString()) }
    }

    /**
     * A slider's step for the engine: a value to set ([Set]) or the end of its drag ([End]). Steps
     * wait in [controlSteps] and go to the engine one at a time, in order; a value that a newer one
     * of the same drag replaces before its turn is dropped, so a fast drag never piles up work the
     * engine would do late (each step it takes asks for a draft, and only the newest is rendered).
     */
    private sealed interface ControlStep {
        class Set(val ed: EditorState, val control: DevelopControl, val value: Double, val begin: Boolean, val straighten: Boolean, val from: Pair<DoubleArray, Double>?) : ControlStep
        class End(val ed: EditorState, val cropping: Boolean, val after: (() -> Unit)? = null) : ControlStep

        /** A tool's own live change (masks, red eye, the lens blur's zone): run under one adjustment, the newest wins. */
        class Live(val ed: EditorState, val tag: String, val label: String, val begin: Boolean, val block: MobileSession.() -> Unit) : ControlStep
    }

    /** The slider steps not yet sent (main thread only). */
    private val controlSteps = ArrayDeque<ControlStep>()
    private var sendingSteps = false

    fun onControlChange(control: DevelopControl, value: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.controls = ed.controls.map { if (it.id == control.id) it.copy(value = value) else it }
        val begin = ed.adjusting != control.id
        ed.adjusting = control.id
        val straighten = control.id == "crop.angle" && ed.tool == MainTool.CROP
        // a turn is one gesture: each move goes from the crop it started with, so the crop keeps its place
        // on the photo and grows back as the angle returns, instead of shrinking with every move
        if (straighten && begin) ed.straightenFrom = ed.crop?.let { it.rect.toDoubleArray() to it.angle }
        val from = if (straighten) ed.straightenFrom else null
        // the newest value of the same drag replaces one still waiting (keeping its "begin")
        val last = controlSteps.lastOrNull()
        if (last is ControlStep.Set && last.ed === ed && last.control.id == control.id) {
            controlSteps.removeAt(controlSteps.lastIndex)
            controlSteps.addLast(ControlStep.Set(ed, control, value, begin || last.begin, straighten, from ?: last.from))
        } else {
            controlSteps.addLast(ControlStep.Set(ed, control, value, begin, straighten, from))
        }
        sendControlSteps(e)
    }

    fun onControlChangeFinished() {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting == null) return
        ed.adjusting = null
        controlSteps.addLast(ControlStep.End(ed, ed.tool == MainTool.CROP))
        sendControlSteps(e)
    }

    /** Send the waiting slider steps to the engine, one after the other (one sender at a time). */
    private fun sendControlSteps(e: Engine) {
        if (sendingSteps) return
        sendingSteps = true
        viewModelScope.launch {
            try {
                while (true) {
                    when (val step = controlSteps.removeFirstOrNull() ?: break) {
                        is ControlStep.Set -> sendControl(e, step)
                        is ControlStep.End -> endControl(e, step)
                        is ControlStep.Live -> sendLive(e, step)
                    }
                }
            } finally {
                sendingSteps = false
            }
        }
    }

    private suspend fun sendControl(e: Engine, step: ControlStep.Set) {
        val ed = step.ed
        // the editor moved on (another photo, or closed): the engine's photo is no longer this one
        if (editor !== ed) return
        val control = step.control
        runCatching {
            e.command {
                if (step.begin) beginAdjustment(control.label)
                if (step.straighten) {
                    val params = JSONObject().put("angle", step.value)
                    step.from?.let { (rect, angle) -> params.put("from", JSONArray(rect.toList())).put("fromAngle", angle) }
                    execute("crop.straighten", params.toString())
                    cropFrame(ed.photoId)
                } else {
                    setControl(control.id, step.value)
                    null
                }
            }
        }
            .onSuccess { frame ->
                if (editor !== ed) return@onSuccess
                if (frame != null) ed.crop = frame
                viewTag = "${control.label} ${"%.2f".format(step.value)}"
                // the crop view doesn't change with the crop's angle; once the drag has ended, the
                // full-quality render its end asks for is what's wanted, not one more draft
                if (!step.straighten && ed.adjusting != null) requestView(draft = true)
                if (ed.sub == "curve" && control.id.startsWith("curve.")) refreshCurve()
            }
            .onFailure { say(it.message) }
    }

    /**
     * A tool's own change while a finger moves (a mask's centre, a red eye's size, the lens blur's zone):
     * [block] runs on the engine under one adjustment named [label] (the first change of a gesture begins
     * it, [liveDone] ends it: one undo step), a draft follows; a newer change of the same [tag] waiting
     * replaces this one.
     */
    fun liveEdit(tag: String, label: String, block: MobileSession.() -> Unit) {
        val ed = editor ?: return
        val e = engine ?: return
        val key = "live:$tag"
        val begin = ed.adjusting != key
        if (begin && ed.adjusting != null) onControlChangeFinished()
        ed.adjusting = key
        val last = controlSteps.lastOrNull()
        if (last is ControlStep.Live && last.ed === ed && last.tag == tag) {
            controlSteps.removeAt(controlSteps.lastIndex)
            controlSteps.addLast(ControlStep.Live(ed, tag, label, begin || last.begin, block))
        } else {
            controlSteps.addLast(ControlStep.Live(ed, tag, label, begin, block))
        }
        sendControlSteps(e)
    }

    /** The end of a [liveEdit] gesture: one undo step, a full render, then [after]. */
    fun liveDone(after: (() -> Unit)? = null) {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting == null) {
            after?.invoke()
            return
        }
        ed.adjusting = null
        controlSteps.addLast(ControlStep.End(ed, false, after))
        sendControlSteps(e)
    }

    private suspend fun sendLive(e: Engine, step: ControlStep.Live) {
        val ed = step.ed
        if (editor !== ed) return
        runCatching {
            e.command {
                if (step.begin) beginAdjustment(step.label)
                step.block(this)
            }
        }
            .onSuccess {
                viewTag = step.label
                if (editor === ed && ed.adjusting != null) requestView(draft = true)
            }
            .onFailure { say(it.message) }
    }

    /** Run [block] on the engine as one step (a tool's tap: add a point, an eye…), then read back what it changed. */
    fun toolEdit(render: Boolean = true, after: (() -> Unit)? = null, block: (MobileSession) -> Unit) = edit(render, after, block)

    /** Read something from the engine (off the main thread), null on failure. */
    suspend fun <T> engineRead(block: MobileSession.() -> T): T? = engine?.let { e -> runCatching { e.command(block) }.getOrNull() }

    private suspend fun endControl(e: Engine, step: ControlStep.End) {
        val ed = step.ed
        if (editor !== ed) return
        runCatching { e.command { endAdjustment(); snapshot(ed.photoId) to (if (step.cropping) cropFrame(ed.photoId) else null) } }.onSuccess { (snap, frame) ->
            ed.update(snap)
            if (frame != null) ed.crop = frame
        }
        if (editor === ed) requestView()
        step.after?.invoke()
    }

    /** Run [block] on the engine, then read back what an edit changes (and render, if [render]). */
    private fun edit(render: Boolean = true, after: (() -> Unit)? = null, block: (MobileSession) -> Unit) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching {
                e.command {
                    block(this)
                    snapshot(ed.photoId)
                }
            }
                .onSuccess {
                    ed.update(it)
                    if (render) requestView()
                    after?.invoke()
                }
                .onFailure { say(it.message) }
        }
    }

    fun resetControl(control: DevelopControl) {
        edit(after = { refreshToolState() }) { it.resetControl(control.id) }
    }

    fun undo() = edit(after = ::refreshToolState) { it.undo() }

    fun redo() = edit(after = ::refreshToolState) { it.redo() }

    /** What the open tool shows of the photo (its masks, spots or crop), read again after an undo or redo. */
    private fun refreshToolState() {
        if (editor?.sub == "curve") refreshCurve()
        when (editor?.tool) {
            MainTool.MASKING -> refreshMasks()
            MainTool.REMOVE -> refreshSpots()
            MainTool.CROP -> refreshCrop()
            else -> {}
        }
    }

    fun resetAll() = edit { it.execute("develop.reset", "{}") }

    /** The undo card's Reset Geometry: develop section [section] back to its defaults (one step). */
    fun resetSectionNamed(section: String) = edit { it.execute("develop.resetSection", JSONObject().put("section", section).toString()) }

    /** The undo card's Reset Masking: every mask gone (one step). */
    fun deleteAllMasks() = edit(after = { refreshMasks() }) { it.execute("mask.deleteAll", "{}") }

    /** The undo card's Reset Remove: every spot removed, healed or cloned gone (one step). */
    fun deleteAllSpots() = edit(after = { refreshSpots() }) {
        it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("spots", JSONArray())).put("label", "Reset Remove").toString())
    }

    fun setWhiteBalance(mode: String) = edit { it.execute("develop.wb", JSONObject().put("mode", mode).toString()) }

    /** White balance from a neutral spot of the photo, at [x], [y] across and down it (0–1). */
    fun pickWhiteBalance(x: Float, y: Float) {
        val ed = editor ?: return
        ed.pickingWb = false
        edit { s ->
            val (px, py) = s.viewGeometry(ed.photoId)?.let { g -> Affine.of(g.toPhoto)?.apply(x.toDouble(), y.toDouble()) } ?: (x.toDouble() to y.toDouble())
            s.execute("develop.wbPick", JSONObject().put("x", px).put("y", py).toString())
        }
    }

    fun setVignetteStyle(style: String) = edit {
        it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("vignette", JSONObject().put("style", style))).put("label", "Vignette Style").toString())
    }

    /** An Optics switch: `remove_ca` or `lens_profile`. */
    fun setOptics(key: String, on: Boolean, label: String) = edit {
        it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("optics", JSONObject().put(key, on))).put("label", label).toString())
    }

    /**
     * A raw switch of the Develop panel: [key] of settings group [group] (`detail.nr_outliers`,
     * `profile.camera_local_tone`), one undo step named [label].
     */
    fun setDevelopFlag(group: String, key: String, on: Boolean, label: String) = edit {
        it.execute("develop.merge", JSONObject().put("settings", JSONObject().put(group, JSONObject().put(key, on))).put("label", label).toString())
    }

    /** Develop's Curve button: Light's curve, over the photo. */
    fun openDevelopCurve() {
        val ed = editor ?: return
        ed.section = EditSection.LIGHT
        openCurve()
    }

    fun setProfile(profile: String) = edit { it.execute("develop.profile", JSONObject().put("id", profile).toString()) }

    fun applyPreset(preset: PresetInfo) {
        val ed = editor ?: return
        ed.lastPreset = preset
        ed.presetAmount = 100f
        edit(after = { say(tr(R.string.msg_preset_applied, engineText(preset.name))) }) { it.applyPreset(preset.id, 100.0) }
    }

    /** The last applied preset at [amount] percent: taken back and applied again, as the desktop does. */
    fun setPresetAmount(amount: Float) {
        val ed = editor ?: return
        val preset = ed.lastPreset ?: return
        ed.presetAmount = amount
        edit { s ->
            if (s.history().undo == "Preset: ${preset.name}") s.undo()
            s.applyPreset(preset.id, amount.toDouble())
        }
    }

    /** Speed review's swipe on Info and rating: the next (+1) or previous (−1) photo, its page still open. */
    fun infoStep(step: Int) {
        val ed = editor ?: return
        if (ed.device != null || neighbourInfo(step) == null) return
        showNeighbour(step)
        editor?.infoPage = true
    }

    private fun ids(): JSONArray = JSONArray().put(editor?.photoId?.toLong() ?: 0L)

    fun setRating(stars: Int) = edit(render = false) {
        it.execute("photo.rate", JSONObject().put("ids", ids()).put("rating", stars).toString())
    }

    fun setFlag(flag: PhotoFlag) = edit(render = false) {
        val name = when (flag) {
            PhotoFlag.PICK -> "pick"
            PhotoFlag.REJECT -> "reject"
            PhotoFlag.UNFLAGGED -> "none"
        }
        it.execute("photo.flag", JSONObject().put("flag", name).put("ids", ids()).toString())
    }

    /** Move the photo to Recently Deleted (its file stays where it is); Undo brings it back. */
    fun removePhoto() {
        val ed = editor ?: return
        val e = engine ?: return
        val params = JSONObject().put("ids", ids()).toString()
        editor = null
        viewModelScope.launch {
            val result = runCatching {
                e.command {
                    releaseView()
                    this.closeEditor()
                    execute("photo.delete", params)
                    historyDepth()
                }
            }
            refreshPhotos()
            result
                .onSuccess { depth ->
                    sayUndoable(tr(R.string.msg_removed_file, ed.info.fileName), depth)
                }
                .onFailure { say(it.message) }
        }
    }

    /**
     * Render the photo with its edits as [choice] says (the choice is kept for next time) into
     * Pictures/LightCraft; with [share], to the system's share sheet instead, leaving no copy in
     * the phone's photos.
     */
    fun export(choice: ExportChoice, share: Boolean = false) {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.exporting) return
        ed.exporting = true
        // an Original export is a one-off: the next export and the quick shares start from the last
        // rendered file type again (a remembered Original quietly exported unedited photos, #14)
        val remembered = if (choice.format == "original") choice.copy(format = exportChoice.format.takeIf { it != "original" } ?: ExportChoice().format) else choice
        exportChoice = remembered
        prefs.edit().putString("export", remembered.prefs()).apply()
        val options = choice.json()
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val file = e.session.export(ed.photoId, options)
                    val app = getApplication<Application>()
                    (if (share) PhotoFiles.shareable(app, file) else PhotoFiles.saveToPictures(app, file)) to file
                }
            }
            ed.exporting = false
            result
                .onSuccess { (uri, file) ->
                    if (share) {
                        PhotoFiles.share(getApplication(), uri, file.mimeType)
                    } else {
                        say(tr(R.string.msg_saved_export, file.fileName, "${file.width}", "${file.height}"), tr(R.string.share)) {
                            PhotoFiles.share(getApplication(), uri, file.mimeType)
                        }
                    }
                }
                .onFailure { say(tr(R.string.msg_export_failed, it.message.orEmpty())) }
        }
    }

    // ------------------------------------------------------------------ tools, favourites and the stack of edits

    /** Run [block] in the view model's scope (the tools' own work: detecting faces, reading settings). */
    fun launch(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    /** The app's own little records (a tool's masks by photo…). */
    fun prefsGet(key: String): String? = prefs.getString(key, null)

    fun prefsPut(key: String, value: String) = prefs.edit().putString(key, value).apply()

    /**
     * Double exposure: photo [p] (with its edits), exported once as a 2048 px JPEG into the app's
     * own files, becomes the open photo's second picture, as one step.
     */
    fun setBlendPhoto(p: PhotoInfo) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            val path = runCatching {
                withContext(Dispatchers.IO) {
                    val dir = java.io.File(getApplication<Application>().filesDir, "blend").apply { mkdirs() }
                    val file = java.io.File(dir, "${p.id}-${p.settingsHash}.jpg")
                    if (!file.exists()) {
                        val out = e.session.export(p.id, JSONObject().put("format", "jpeg").put("quality", 90).put("longEdge", 2048).toString())
                        file.writeBytes(out.bytes)
                    }
                    file.absolutePath
                }
            }.onFailure { say(it.message) }.getOrNull() ?: return@launch
            if (editor !== ed) return@launch
            val creative = JSONObject().put("blend_file", path)
            if ((ed.control("fx.blend")?.value ?: 0.0) <= 0.0) creative.put("blend", 50.0)
            toolEdit { it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("creative", creative)).put("label", "Double Exposure").toString()) }
        }
    }

    /** The favourite tools' ids (Favorites, in the bar), kept between launches. */
    var favorites by mutableStateOf(prefs.getString("favorites", null)?.split(',')?.filter { it.isNotBlank() } ?: defaultFavorites)
        private set

    /** A long press on a tool: into Favorites, or out of them. */
    fun toggleFavorite(id: String) {
        val on = id !in favorites
        favorites = if (on) favorites + id else favorites - id
        prefs.edit().putString("favorites", favorites.joinToString(",")).apply()
        say(tr(if (on) R.string.favorite_added else R.string.favorite_removed))
    }

    /** Open [tool]: a tool of sliders over the photo, or the editor's own screen it stands for. */
    fun openTool(tool: EditTool) {
        val ed = editor ?: return
        if (ed.paramTool != null || ed.legacyTool != null || ed.tool != null) return
        ed.toolsSheet = false
        ed.sub = null
        ed.targeting = null
        when (tool.kind) {
            ToolKind.AUTO -> {
                runAction(QuickAction.AUTO)
                noteApplied(ed, "basic")
            }
            ToolKind.SLIDERS, ToolKind.CUSTOM -> {
                ed.paramIndex = 0
                markMode(ed)
                ed.paramTool = tool
                tool.custom?.let { c ->
                    // where the view's points are on the photo, for the tool's touches
                    engine?.let { e -> viewModelScope.launch { runCatching { e.command { viewGeometry(ed.photoId) } }.onSuccess { ed.geometry = it } } }
                    c.open(this, ed)
                }
                if (tool.blackAndWhite && ed.state?.blackAndWhite != true) edit { it.execute("develop.treatment", JSONObject().put("bw", true).toString()) }
            }
            ToolKind.CROP -> {
                ed.legacyTool = tool
                selectTool(MainTool.CROP)
            }
            ToolKind.PROFILES -> {
                ed.legacyTool = tool
                ed.tool = MainTool.EDIT
                selectSection(EditSection.PROFILES)
            }
            ToolKind.MASKS, ToolKind.BRUSH -> {
                ed.legacyTool = tool
                selectTool(MainTool.MASKING)
                if (tool.kind == ToolKind.BRUSH) addMask("brush")
            }
            else -> {
                ed.legacyTool = tool
                markMode(ed)
                when (tool.kind) {
                    ToolKind.CURVE -> {
                        ed.tool = MainTool.EDIT
                        ed.section = EditSection.LIGHT
                        openCurve()
                    }
                    ToolKind.MIX -> {
                        ed.tool = MainTool.EDIT
                        ed.section = EditSection.COLOR
                        ed.sub = "mix"
                    }
                    ToolKind.GRADING -> {
                        ed.tool = MainTool.EDIT
                        ed.section = EditSection.COLOR
                        ed.sub = "grading"
                    }
                    ToolKind.DEVELOP -> {
                        ed.tool = MainTool.EDIT
                        ed.section = EditSection.DEVELOP
                    }
                    ToolKind.OPTICS -> {
                        ed.tool = MainTool.EDIT
                        ed.section = EditSection.OPTICS
                    }
                    ToolKind.HEAL -> selectTool(MainTool.REMOVE)
                    ToolKind.STYLES -> selectTool(MainTool.PRESETS)
                    else -> {}
                }
            }
        }
        requestView()
    }

    /** ✓: keep the open tool's changes and close it. */
    fun applyTool() {
        val ed = editor ?: return
        ed.paramTool?.let { t ->
            ed.paramTool = null
            ed.modeMark = null
            ed.barPill = null
            noteApplied(ed, t.id)
            refreshStack()
            return
        }
        val t = ed.legacyTool ?: return
        when (t.kind) {
            ToolKind.CROP -> if (ed.tool == MainTool.CROP) applyCrop()
            ToolKind.PROFILES -> if (ed.section == EditSection.PROFILES) applyProfiles()
            ToolKind.MASKS, ToolKind.BRUSH -> if (ed.maskingMode) applyMasking()
            else -> {}
        }
        ed.modeMark = null
        closeLegacy(ed)
        noteApplied(ed, if (t.kind == ToolKind.BRUSH) "masks" else t.id)
        refreshStack()
    }

    /** ✕: take back every change the open tool made, and close it. */
    fun cancelTool() {
        val ed = editor ?: return
        if (ed.paramTool != null) {
            ed.paramTool = null
            ed.barPill = null
            discardMode(ed)
            refreshStack()
            return
        }
        val t = ed.legacyTool ?: return
        when (t.kind) {
            ToolKind.CROP -> if (ed.tool == MainTool.CROP) cancelCrop() else discardMode(ed)
            ToolKind.PROFILES -> if (ed.section == EditSection.PROFILES) cancelProfiles() else discardMode(ed)
            ToolKind.MASKS, ToolKind.BRUSH -> if (ed.maskingMode) cancelMasking() else discardMode(ed)
            else -> discardMode(ed)
        }
        closeLegacy(ed)
        refreshStack()
    }

    /** The editor's own screen a tool opened has closed by itself (its own Cancel or Apply, its Done). */
    fun legacyClosed() {
        val ed = editor ?: return
        val t = ed.legacyTool ?: return
        ed.modeMark = null
        closeLegacy(ed)
        noteApplied(ed, if (t.kind == ToolKind.BRUSH) "masks" else t.id)
        refreshStack()
    }

    private fun closeLegacy(ed: EditorState) {
        ed.legacyTool = null
        ed.tool = null
        ed.section = null
        ed.sub = null
        ed.targeting = null
        ed.pickingWb = false
        ed.maskSection = null
        ed.maskPicker = null
        ed.rangePicker = null
        ed.selectedSpot = null
        requestView()
    }

    /** The order tools were first applied to a photo in (its stack), kept with the app. */
    private fun stackOrder(photo: ULong): List<String> = prefs.getString("stack:$photo", null)?.split(',')?.filter { it.isNotBlank() } ?: emptyList()

    private fun noteApplied(ed: EditorState, id: String) {
        val order = stackOrder(ed.photoId)
        if (id !in order) prefs.edit().putString("stack:${ed.photoId}", (order + id).joinToString(",")).apply()
    }

    /** Values a hidden tool set aside (control id → value), if it is hidden. */
    private fun hiddenValues(photo: ULong, tool: String): JSONObject? = prefs.getString("hidden:$photo:$tool", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Read again which settings groups differ from the photo as imported (the stack's legacy tools). */
    fun refreshStack() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { modifiedGroups(ed.photoId) } }.onSuccess { ed.modifiedGroups = it.toSet() }
        }
    }

    /** Whether [tool] has changed the photo (sliders off their defaults, or its settings group). */
    private fun applied(ed: EditorState, tool: EditTool): Boolean = when (tool.kind) {
        ToolKind.SLIDERS -> tool.params.any { ed.paramControl(it)?.isChanged == true } || (tool.blackAndWhite && ed.state?.blackAndWhite == true)
        ToolKind.CUSTOM -> tool.custom?.applied(this, ed) == true
        ToolKind.BRUSH, ToolKind.AUTO, ToolKind.STYLES, ToolKind.DEVELOP -> false
        else -> tool.group != null && tool.group in ed.modifiedGroups
    }

    /** The stack of edits: the tools applied (or hidden), in the order they were first applied. */
    fun stackItems(ed: EditorState): List<StackItem> {
        val order = stackOrder(ed.photoId)
        val shown = toolsFor(ed).filter { t -> applied(ed, t) || hiddenValues(ed.photoId, t.id) != null || (t.kind == ToolKind.MASKS && ed.masks.isNotEmpty() && ed.masks.none { it.visible }) }
        return shown.sortedBy { t -> order.indexOf(t.id).let { if (it < 0) 1000 + editTools.indexOf(t) else it } }
            .map { t -> StackItem(t, hiddenValues(ed.photoId, t.id) != null || (t.kind == ToolKind.MASKS && ed.masks.isNotEmpty() && ed.masks.none { it.visible })) }
    }

    fun canHide(tool: EditTool) = tool.kind == ToolKind.SLIDERS || tool.kind == ToolKind.MASKS

    /** Hide [tool] (its values set aside, the sliders back at their defaults) or show it again. */
    fun setToolHidden(tool: EditTool, hide: Boolean) {
        val ed = editor ?: return
        val key = "hidden:${ed.photoId}:${tool.id}"
        if (tool.kind == ToolKind.MASKS) {
            val ids = ed.masks.map { it.id }
            edit(after = { refreshMasks() }) { s -> ids.forEach { id -> s.execute("mask.visible", JSONObject().put("id", id.toLong()).put("visible", !hide).toString()) } }
            return
        }
        if (hide) {
            val values = JSONObject()
            tool.params.mapNotNull { ed.paramControl(it) }.filter { it.isChanged }.forEach { values.put(it.id, it.value) }
            if (tool.blackAndWhite && ed.state?.blackAndWhite == true) values.put("treatment.bw", true)
            prefs.edit().putString(key, values.toString()).apply()
            edit(after = ::refreshStack) { s -> resetTool(s, tool, values) }
        } else {
            val values = hiddenValues(ed.photoId, tool.id) ?: return
            prefs.edit().remove(key).apply()
            edit(after = ::refreshStack) { s ->
                s.beginAdjustment(tool.label)
                try {
                    values.keys().forEach { k -> if (k == "treatment.bw") s.execute("develop.treatment", JSONObject().put("bw", true).toString()) else s.setControl(k, values.getDouble(k)) }
                } finally {
                    s.endAdjustment()
                }
            }
        }
    }

    /** [tool]'s sliders back to their defaults (and its black and white off), as one step. */
    private fun resetTool(s: ai.storyteller.lightcraft.core.MobileSession, tool: EditTool, values: JSONObject) {
        s.beginAdjustment(tool.label)
        try {
            values.keys().forEach { k -> if (k == "treatment.bw") s.execute("develop.treatment", JSONObject().put("bw", false).toString()) else s.resetControl(k) }
        } finally {
            s.endAdjustment()
        }
    }

    /** Take [tool] off the photo: its sliders back to their defaults, or its screen's edits removed. */
    fun deleteTool(tool: EditTool) {
        val ed = editor ?: return
        prefs.edit().remove("hidden:${ed.photoId}:${tool.id}").putString("stack:${ed.photoId}", (stackOrder(ed.photoId) - tool.id).joinToString(",")).apply()
        val after = { refreshStack(); refreshMasks(); refreshSpots() }
        when (tool.kind) {
            ToolKind.SLIDERS -> {
                val values = JSONObject()
                tool.params.mapNotNull { ed.paramControl(it) }.filter { it.isChanged }.forEach { values.put(it.id, it.value) }
                if (tool.blackAndWhite && ed.state?.blackAndWhite == true) values.put("treatment.bw", true)
                edit(after = after) { s -> resetTool(s, tool, values) }
            }
            ToolKind.CROP -> edit(after = after) { it.execute("crop.reset", "{}") }
            ToolKind.MASKS -> edit(after = after) { it.execute("mask.deleteAll", "{}") }
            ToolKind.HEAL -> edit(after = after) { it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("spots", JSONArray())).put("label", "Reset Remove").toString()) }
            else -> {
                val section = when (tool.kind) {
                    ToolKind.CURVE -> "curve"
                    ToolKind.MIX -> "mixer"
                    ToolKind.GRADING -> "grading"
                    ToolKind.PROFILES -> "profile"
                    ToolKind.OPTICS -> "optics"
                    else -> null
                }
                if (section != null) {
                    edit(after = after) { it.execute("develop.resetSection", JSONObject().put("section", section).toString()) }
                } else {
                    tool.custom?.delete(this, ed)
                }
            }
        }
    }

    companion object {
        /** Long edge the grid asks for (the engine caches thumbnails at 128, 256, 384 and 512 px). */
        const val THUMB_EDGE = 384

        /** The grid's photo sizes, against the middle one, as the reference's pinch steps (0.15, 0.22, 0.30, 0.45, 0.90 of its scale). */
        val GRID_SIZES = listOf(0.5f, 0.733f, 1f, 1.5f, 3f)

        /** The most photos the system is asked to delete at once. */
        const val DELETE_BATCH = 500

        /** Long edge of preset and profile previews. */
        const val LOOK_EDGE = 256
    }
}
