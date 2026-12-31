package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.R
import ai.storyteller.lightcraft.core.engineVersion
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import org.json.JSONObject

/** A page's row text and its notes under it, sampled from the reference's preferences. */
private val pageText = Color(0xFFEBEBEB)
private val pageNote = Color(0xFF8D8D8D)

/**
 * A page from the menu drawer, as the reference's (Preferences, Local storage, About): over the
 * whole screen at once (no motion, as its), a 56 dp bar with back (55.9 dp) and the title at
 * 75.9 dp, then the page on black. Back returns to the drawer.
 */
@Composable
fun DrawerPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onBack)
    val config = LocalConfiguration.current
    if (config.screenWidthDp > config.screenHeightDp) {
        PageDialog(title, onBack, content)
        return
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Lc.canvas)
            // taps stay on the page
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        Column(Modifier.fillMaxWidth().background(Lc.bar)) {
            StatusStrip()
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                BarButton(MdIcon.ArrowBack, tr(R.string.back), size = 55.9.dp, tint = Lc.text, onClick = onBack)
                Spacer(Modifier.width(20.dp))
                Text(title, color = Lc.text, fontFamily = Inter, fontSize = 18.sp, modifier = Modifier.semantics { heading() })
            }
        }
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/**
 * Sideways the reference shows these pages as a 500 × 420.3 dp card (9.7 dp corners) in the middle
 * of the screen, over the dimmed drawer: the title 68 dp in, close (×), a 2 dp line, then the rows.
 */
@Composable
private fun PageDialog(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onBack),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(500.dp)
                .height(420.3.dp)
                .clip(RoundedCornerShape(9.7.dp))
                .background(Lc.bar)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        ) {
            Box(Modifier.fillMaxWidth().height(56.dp)) {
                Text(title, color = Lc.text, fontFamily = Inter, fontSize = 18.sp, modifier = Modifier.align(Alignment.CenterStart).padding(start = 68.dp).semantics { heading() })
                Box(Modifier.align(Alignment.CenterStart).offset(x = 406.4.dp)) {
                    BarButton(MdIcon.Close, tr(R.string.close), size = 48.dp, iconSize = 22.5.dp, tint = Lc.text, onClick = onBack)
                }
            }
            Box(Modifier.fillMaxWidth().height(2.dp).background(Lc.divider))
            CompositionLocalProvider(LocalInDialog provides true) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 8.dp), content = content)
            }
        }
    }
}

/** In [PageDialog]: the groups span the card. */
private val LocalInDialog = staticCompositionLocalOf { false }

/** A group of a page's rows: `#1d1d1d` on black, 500 dp at most, 7.8 dp from the one above. */
@Composable
private fun PageGroup(content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(7.8.dp))
    val margin = if (LocalInDialog.current) 0.dp else 12.6.dp
    Column(Modifier.padding(horizontal = margin).widthIn(max = 500.dp).fillMaxWidth().background(Lc.bar), content = content)
}

/** A setting with a switch, and what it does under it (the reference's: 16 sp, its note 13 sp). */
@Composable
private fun PageSwitch(label: String, note: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(start = 13.7.dp, end = 12.7.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = pageText, fontFamily = Inter, fontSize = 16.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
            LcSwitch(checked)
        }
        note?.let {
            Text(it, color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp, modifier = Modifier.padding(bottom = 12.dp))
        }
    }
}

/** A heading in a group, in capitals (`IMAGE QUALITY`). */
@Composable
private fun PageHeading(text: String) {
    Text(text.uppercase(Locale.ROOT), color = pageText, fontFamily = Inter, fontSize = 16.sp, modifier = Modifier.fillMaxWidth().padding(start = 13.7.dp, top = 14.dp, bottom = 6.dp))
}

/** A setting that opens more (the reference's: 45.2 dp, 16 sp, its value grey before a chevron). */
@Composable
private fun PageRow(label: String, value: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(45.2.dp).clickable(role = Role.Button, onClick = onClick).padding(start = 13.7.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = pageText, fontFamily = Inter, fontSize = 16.sp, modifier = Modifier.weight(1f))
        value?.let { Text(it, color = pageValue, fontFamily = Inter, fontSize = 16.sp, maxLines = 1, modifier = Modifier.padding(start = 12.dp).widthIn(max = 200.dp)) }
        MdIcon(MdIcon.ChevronRight, null, tint = pageValue, size = 22.dp)
    }
}

private val pageValue = Color(0xFF848484)

/** A row of the raw defaults sheet, as the reference's: 48 dp, the label 16 dp in (17 sp), a tick or a chevron at the end. */
@Composable
private fun OptionRow(label: String, selected: Boolean = false, chevron: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).clickable(role = Role.Button, onClick = onClick).padding(start = 16.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = if (selected) Lc.choice else pageText, fontFamily = Inter, fontSize = 17.sp, maxLines = 1, modifier = Modifier.weight(1f))
        when {
            selected -> MdIcon(MdIcon.Check, tr(R.string.selected), tint = Lc.check)
            chevron -> MdIcon(MdIcon.ChevronRight, null, tint = pageText)
        }
    }
}

/** Preferences: how photos come in, how the grid looks and how photos render. */
@Composable
fun PreferencesPage(vm: AppViewModel, onBack: () -> Unit) {
    var gpu by remember { mutableStateOf<Boolean?>(null) }
    var sub by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { gpu = vm.gpuEnabled() }
    if (sub == "import") {
        ImportOptionsPage(vm) { sub = null }
        return
    }
    DrawerPage(tr(R.string.preferences), onBack) {
        // the reference's rows that open pages come first
        PageGroup { PageRow(tr(R.string.photo_import_options), null) { sub = "import" } }
        PageGroup {
            PageHeading(tr(R.string.pref_preview_mode))
            OptionRow(tr(R.string.preview_gpu), selected = vm.previewMode == "gpu") { vm.choosePreviewMode("gpu") }
            OptionRow(tr(R.string.preview_compat), selected = vm.previewMode != "gpu") { vm.choosePreviewMode("compat") }
            val note = vm.previewFallback?.let { tr(R.string.preview_auto, it) } ?: tr(R.string.pref_preview_mode_note)
            Text(note, color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp, modifier = Modifier.padding(start = 13.7.dp, end = 12.7.dp, bottom = 12.dp))
        }
        gpu?.let { on ->
            PageGroup {
                PageHeading(tr(R.string.rendering))
                PageSwitch(tr(R.string.render_with_the_gpu), tr(R.string.faster_where_the_phone_s_graphics_driver_can_run), on) { v ->
                    gpu = v
                    vm.setGpu(v)
                }
                PageSwitch(tr(R.string.render_stats), tr(R.string.render_stats_note), vm.showRenderStats) { vm.setRenderStats(it) }
            }
        }
        PageGroup {
            PageHeading(tr(R.string.diagnostics))
            PageSwitch(tr(R.string.red_eye_diagnostic), tr(R.string.red_eye_diagnostic_note), vm.showRedEyeDiagnostic) { vm.setRedEyeDiagnostic(it) }
        }
    }
}

/**
 * Photo import options, as the reference's: the raw defaults (LightCraft's own, or a preset of
 * yours or LightCraft's, on a sheet as the reference's) and a copyright given to photos that come in
 * without one. The library keeps them; they apply as photos are added.
 */
@Composable
private fun ImportOptionsPage(vm: AppViewModel, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadImportDefaults() }
    val d = vm.importDefaults
    val rawPreset = d?.optString("rawPreset")?.takeIf { it.isNotBlank() && it != "null" }
    val presetName = rawPreset?.let { id -> vm.presets.firstOrNull { it.id == id }?.name }
    val copyright = d?.optString("copyright").orEmpty()
    var sheet by remember { mutableStateOf<String?>(null) }
    var editingCopyright by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        DrawerPage(tr(R.string.photo_import_options), onBack) {
            PageGroup {
                PageRow(tr(R.string.raw_defaults), if (rawPreset == null) tr(R.string.lightcraft_default) else presetName ?: tr(R.string.preset)) { sheet = "raw" }
                PageRow(tr(R.string.add_copyright), copyright.ifBlank { tr(R.string.off) }) { editingCopyright = true }
            }
            Text(
                tr(R.string.raw_defaults_are_how_raw_photos_look_as_they_com),
                color = pageNote,
                fontFamily = Inter,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 26.3.dp, vertical = 10.dp).widthIn(max = 474.dp),
            )
        }
        OverlayHost(sheet) { which ->
            LcSheet({ sheet = null }) {
                if (which == "raw") {
                    // the reference's sheet: its default or a preset (ticked), then Choose preset
                    Spacer(Modifier.height(10.dp))
                    OptionRow(tr(R.string.lightcraft_default), selected = rawPreset == null) {
                        sheet = null
                        vm.changeImportDefaults(JSONObject().put("rawPreset", "default"))
                    }
                    OptionRow(presetName?.let { tr(R.string.msg_preset_applied, engineText(it)) } ?: tr(R.string.preset), selected = rawPreset != null) { sheet = "presets" }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF171717)))
                    OptionRow(tr(R.string.choose_preset), chevron = true) { sheet = "presets" }
                    Spacer(Modifier.height(8.dp))
                } else {
                    SheetHeading(tr(R.string.presets))
                    vm.presets.groupBy { it.group }.forEach { (group, presets) ->
                        Text(engineText(group), color = pageNote, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 4.dp))
                        presets.forEach { p ->
                            OptionRow(engineText(p.name), selected = p.id == rawPreset) {
                                sheet = null
                                vm.changeImportDefaults(JSONObject().put("rawPreset", p.id))
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
    if (editingCopyright) {
        NameDialog(tr(R.string.add_copyright), tr(R.string.done_2), initial = copyright, allowBlank = true, fieldLabel = tr(R.string.copyright_empty_none), onDismiss = { editingCopyright = false }) { text ->
            editingCopyright = false
            vm.changeImportDefaults(JSONObject().put("copyright", text.trim()))
        }
    }
}

/** Local storage, as the reference's page: the phone's space used, then what LightCraft's library takes. */
@Composable
fun StoragePage(vm: AppViewModel, onBack: () -> Unit) {
    var info by remember { mutableStateOf<StorageInfo?>(null) }
    LaunchedEffect(Unit) { info = vm.storageInfo() }
    var details by remember { mutableStateOf(true) }
    DrawerPage(tr(R.string.local_storage), onBack) {
        val s = info
        Column(Modifier.padding(horizontal = 32.6.dp).widthIn(max = 460.dp).fillMaxWidth()) {
            Spacer(Modifier.height(27.7.dp))
            Text(tr(R.string.storage_used), color = pageNote, fontFamily = Inter, fontSize = 13.sp)
            Spacer(Modifier.height(15.dp))
            Text(tr(R.string.phone_storage), color = pageText, fontFamily = Inter, fontSize = 15.sp)
            Spacer(Modifier.height(36.dp))
            Text(tr(R.string.space_used), color = pageNote, fontFamily = Inter, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            // the phone's space: used, of which LightCraft's library in blue
            val total = s?.deviceTotal?.coerceAtLeast(1L) ?: 1L
            Box(Modifier.fillMaxWidth().height(7.8.dp).background(Lc.divider)) {
                if (s != null) {
                    Box(Modifier.fillMaxWidth(((s.deviceTotal - s.deviceFree).toFloat() / total).coerceIn(0f, 1f)).height(7.8.dp).background(Lc.textDim))
                    Box(Modifier.fillMaxWidth((s.libraryBytes.toFloat() / total).coerceIn(0f, 1f)).height(7.8.dp).background(Lc.highlight))
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth()) {
                Text(s?.let { tr(R.string.storage_used_of, gb(it.deviceTotal - it.deviceFree), gb(it.deviceTotal)) } ?: "…", color = pageText, fontFamily = Inter, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Text(s?.let { "${gb(it.deviceFree)} free" } ?: "", color = pageText, fontFamily = Inter, fontSize = 15.sp)
            }
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth().height(47.7.dp).clickable(role = Role.Button) { details = !details },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.width(7.8.dp))
                MdIcon(if (details) MdIcon.ExpandMore else MdIcon.ChevronRight, null, tint = pageText, size = 16.dp)
                Spacer(Modifier.width(12.2.dp))
                Text(tr(R.string.details), color = pageText, fontFamily = Inter, fontSize = 15.sp)
            }
            if (details && s != null) {
                DetailRow(Lc.highlight, tr(R.string.storage_library, "${s.photos}"), gb(s.libraryBytes))
                DetailRow(Lc.textDim, tr(R.string.everything_else), gb((s.deviceTotal - s.deviceFree - s.libraryBytes).coerceAtLeast(0L)))
                DetailRow(Lc.divider, tr(R.string.free), gb(s.deviceFree))
                Spacer(Modifier.height(12.dp))
                Text(s.libraryPath, color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp)
            }
        }
    }
}

@Composable
private fun DetailRow(colour: Color, label: String, value: String) {
    Row(Modifier.fillMaxWidth().height(34.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.2.dp)) {
        Box(Modifier.size(10.2.dp).background(colour))
        Text(label, color = pageText, fontFamily = Inter, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(value, color = pageText, fontFamily = Inter, fontSize = 15.sp)
    }
}

private fun gb(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    else -> String.format(Locale.ROOT, "%.0f MB", bytes / (1024.0 * 1024))
}

/** About LightCraft, laid out as the reference's page: the app and its version, then what it's made of, in our words. */
@Composable
fun AboutPage(vm: AppViewModel, onBack: () -> Unit) {
    var text by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { text = vm.about() }
    val uri = LocalUriHandler.current
    DrawerPage(tr(R.string.about_lightcraft), onBack) {
        Column(Modifier.padding(horizontal = 28.7.dp).widthIn(max = 468.dp).fillMaxWidth()) {
            Spacer(Modifier.height(23.8.dp))
            Row(Modifier.fillMaxWidth()) {
                Text(tr(R.string.lightcraft_android), color = pageText, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text("v${engineVersion()}", color = pageText, fontFamily = Inter, fontSize = 13.sp)
            }
            Spacer(Modifier.height(16.dp))
            Text(tr(R.string.open_source_under_the_mit_or_apache_2_0_licence), color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp)
            Spacer(Modifier.height(16.dp))
            Text(text, color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp)
            AboutLink(tr(R.string.source_code), HELP_URL) { runCatching { uri.openUri(HELP_URL) } }
            AboutLink(tr(R.string.third_party_licences), "$HELP_URL/blob/main/apps/lightcraft-android/README.md") {
                runCatching { uri.openUri("$HELP_URL/blob/main/apps/lightcraft-android/README.md") }
            }
        }
    }
}

@Composable
private fun AboutLink(heading: String, link: String, onClick: () -> Unit) {
    Spacer(Modifier.height(16.dp))
    Text(heading, color = pageNote, fontFamily = Inter, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    Text(
        link.removePrefix("https://"),
        color = Lc.highlight,
        fontFamily = Inter,
        fontSize = 13.sp,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(vertical = 14.dp),
    )
}
