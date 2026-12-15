package ai.storyteller.lightcraft.engine

import android.view.Surface

/**
 * The window of a [Surface] for the engine's GPU to draw the editor's view into (Rust:
 * `crates/android-surface`). [attach] takes a reference on the native window and returns a handle
 * for `MobileSession.attachViewSurface`, which takes it over; [release] lets go of a handle that
 * was never handed over.
 */
object NativeSurface {
    init {
        System.loadLibrary("lightcraft_android")
    }

    /** A handle on [surface]'s native window (0: none). */
    @JvmStatic external fun attach(surface: Surface): Long

    @JvmStatic external fun release(handle: Long)
}
