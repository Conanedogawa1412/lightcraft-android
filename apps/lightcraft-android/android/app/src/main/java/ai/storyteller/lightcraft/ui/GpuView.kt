package ai.storyteller.lightcraft.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Where the GPU draws the editor's photo itself: a [TextureView] whose window the engine renders
 * into (wgpu, Vulkan), so a slider drag or a pinch never goes through a bitmap or a recomposition.
 * Hidden ([visible] false) until a picture of the open photo has been drawn into it. A
 * [TextureView] rather than a `SurfaceView`: it is clipped, layered and moved as any view is, so
 * the bars and overlays over the photo stay exactly where they are.
 */
@Composable
fun GpuView(vm: AppViewModel, visible: Boolean, modifier: Modifier) {
    AndroidView(
        factory = { context ->
            TextureView(context).apply {
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        val surface = Surface(texture)
                        vm.attachViewSurface(surface, width, height)
                        // (the native window keeps its own reference)
                        surface.release()
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = vm.resizeViewSurface(width, height)

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        vm.detachViewSurface()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                }
            }
        },
        update = { it.alpha = if (visible) 1f else 0f },
        modifier = modifier,
    )
}
