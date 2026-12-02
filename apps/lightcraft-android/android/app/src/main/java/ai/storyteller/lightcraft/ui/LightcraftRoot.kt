package ai.storyteller.lightcraft.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * How long a plain message (no action) stays: 2 s. Material's Short is 4 s, and longer still with
 * an accessibility service on; a message such as "Auto settings applied" only confirms a tap.
 */
private const val MESSAGE_MILLIS = 2_000L

/** The library grid, or the editor when a photo is open; snackbars for both. */
@Composable
fun LightcraftRoot(vm: AppViewModel, onPickPhotos: () -> Unit, onPickFiles: () -> Unit, onCamera: () -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    // kept here so the grid's scroll position survives a visit to the editor
    val grid = rememberLazyListState()
    LaunchedEffect(vm) {
        // the message on screen when it is only information: a newer message replaces it at once
        // instead of waiting its turn (a message with an action, such as Undo, keeps its time)
        var plain: Job? = null
        for (m in vm.messages) {
            plain?.cancelAndJoin()
            plain = null
            if (m.actionLabel == null) {
                plain = launch {
                    withTimeoutOrNull(MESSAGE_MILLIS) {
                        snackbar.showSnackbar(m.text, withDismissAction = true, duration = SnackbarDuration.Indefinite)
                    }
                }
            } else {
                val result = snackbar.showSnackbar(m.text, actionLabel = m.actionLabel, duration = SnackbarDuration.Long)
                if (result == SnackbarResult.ActionPerformed) m.action?.invoke()
            }
        }
    }
    val editor = vm.editor
    // the library's message (and its Undo) stays with the library
    LaunchedEffect(editor != null) { if (editor != null) snackbar.currentSnackbarData?.dismiss() }
    // the editor fading out still needs the photo it showed
    val last = remember { arrayOfNulls<EditorState>(1) }
    if (editor != null) last[0] = editor
    BackHandler(enabled = editor != null) { vm.back() }
    Box {
        Crossfade(targetState = editor != null, label = "screen") { editing ->
            val ed = if (editing) vm.editor ?: last[0] else null
            if (ed == null) LibraryScreen(vm, snackbar, grid, onPickPhotos, onPickFiles, onCamera) else EditorScreen(vm, ed, snackbar)
        }
        if (vm.slideshow != null) Slideshow(vm)
    }
}
