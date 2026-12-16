package ai.storyteller.lightcraft.ui

import android.graphics.PixelFormat
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Where the GPU draws the editor's photo itself: a [SurfaceView] whose window the engine renders
 * into (wgpu, Vulkan), so a slider drag or a pinch never goes through a bitmap or a recomposition.
 *
 * A [SurfaceView] (1.0.1) rather than the `TextureView` of 1.0.0: the system composes its pictures
 * straight to the screen, whatever the app's main thread does. A `TextureView` hands its buffers
 * back only when the main thread draws it again, so the GPU could run out of buffers to draw into
 * and the photo stayed as it was until it was opened again. The surface lies under the app's
 * window: whatever the editor draws over the photo (bars, the comparison's line, Compose's picture
 * until the GPU has drawn one) stays over it.
 */
@Composable
fun GpuView(vm: AppViewModel, modifier: Modifier) {
    AndroidView(
        factory = { context ->
            SurfaceView(context).apply {
                holder.setFormat(PixelFormat.RGBA_8888)
                holder.addCallback(
                    object : SurfaceHolder.Callback {
                        /** Handed to the engine (sizes then go to [AppViewModel.resizeViewSurface]). */
                        var attached = false

                        override fun surfaceCreated(holder: SurfaceHolder) = Unit

                        // (always called after surfaceCreated, with the surface's size)
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            if (width <= 0 || height <= 0) return
                            if (!attached) {
                                attached = true
                                // (the native window keeps its own reference: the holder's surface is not released here)
                                vm.attachViewSurface(holder.surface, width, height)
                            } else {
                                vm.resizeViewSurface(width, height)
                            }
                        }

                        // returns once nothing draws into it any more, as the system asks
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            attached = false
                            vm.detachViewSurface()
                        }
                    },
                )
            }
        },
        modifier = modifier,
    )
}
