package ai.storyteller.lightcraft

import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.engine.NativeSurface
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The editor's live preview on a phone (1.0.0's regression): an exposure change made while the photo
 * is open must change the pixels on screen, without opening the photo again.
 *
 * GPU direct: the engine draws into a real window (an [ImageReader]'s surface, which the test reads
 * as the screen would show it), exactly as into the editor's `SurfaceView`. Compatibility: the
 * pictures the bitmap path shows. Run with `./gradlew connectedDebugAndroidTest`.
 */
@RunWith(AndroidJUnit4::class)
class LivePreviewTest {
    private lateinit var session: MobileSession
    private var photo: ULong = 0u

    @Before
    fun open() {
        session = MobileSession.demo()
        photo = session.photos().first().id
        session.openPhoto(photo)
    }

    @After
    fun close() {
        runCatching { session.detachViewSurface() }
        session.close()
    }

    /** The mean brightness of RGBA pixels ([stride] bytes a row). */
    private fun mean(bytes: java.nio.ByteBuffer, width: Int, height: Int, stride: Int): Double {
        var sum = 0L
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * stride + x * 4
                sum += (bytes.get(i).toInt() and 0xff) + (bytes.get(i + 1).toInt() and 0xff) + (bytes.get(i + 2).toInt() and 0xff)
            }
        }
        return sum / (3.0 * width * height)
    }

    /** The latest picture the window received (waits for it up to 2 s), as its mean brightness. */
    private fun shown(reader: ImageReader): Double {
        val until = SystemClock.elapsedRealtime() + 2000
        while (SystemClock.elapsedRealtime() < until) {
            val image = reader.acquireLatestImage()
            if (image != null) {
                image.use {
                    val plane = it.planes[0]
                    return mean(plane.buffer, it.width, it.height, plane.rowStride)
                }
            }
            SystemClock.sleep(10)
        }
        throw AssertionError("no picture reached the window within 2 s")
    }

    @Test
    fun gpuDirect_theScreenFollowsTheExposureSlider() {
        val (w, h) = 320 to 480
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3, HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_CPU_READ_OFTEN)
        try {
            val handle = NativeSurface.attach(reader.surface)
            assumeTrue("no native window", handle != 0L)
            val gpu = runCatching { session.attachViewSurface(handle, w.toUInt(), h.toUInt()) }
            // (an emulator without a usable Vulkan GPU: Compatibility is what the app shows there, tested below)
            assumeTrue("no GPU for the view: ${gpu.exceptionOrNull()?.message}", gpu.isSuccess)
            val first = session.presentView(photo, w.toUInt(), h.toUInt(), false, false, null)!!
            assertTrue("the open photo reached the screen: ${first.failure}", first.presented)
            var last = shown(reader)
            // a drag, as the editor sends it: drafts at each move
            session.beginAdjustment("Exposure")
            for (v in listOf(0.5, 1.0, 1.5)) {
                session.setControl("light.exposure", v)
                val pv = session.presentView(photo, (w / 2).toUInt(), (h / 2).toUInt(), true, false, null)!!
                assertTrue("the draft at $v reached the screen: ${pv.failure}", pv.presented)
                val now = shown(reader)
                assertTrue("brighter on screen at exposure $v: $now after $last", now > last + 1.0)
                last = now
            }
            session.endAdjustment()
            val full = session.presentView(photo, w.toUInt(), h.toUInt(), false, false, null)!!
            assertTrue(full.presented)
            assertTrue("frames are counted", full.framesPresented > first.framesPresented)
        } finally {
            runCatching { session.detachViewSurface() }
            reader.close()
        }
    }

    @Test
    fun compatibility_theShownPicturesFollowTheExposureSlider() {
        val before = session.renderView(photo, 320u, 480u, false, false, null)
        session.beginAdjustment("Exposure")
        session.setControl("light.exposure", 1.5)
        val draft = session.renderView(photo, 160u, 240u, true, false, null)
        session.endAdjustment()
        val after = session.renderView(photo, 320u, 480u, false, false, null)
        val m = { img: ai.storyteller.lightcraft.core.RenderedImage ->
            mean(java.nio.ByteBuffer.wrap(img.rgba), img.width.toInt(), img.height.toInt(), img.width.toInt() * 4)
        }
        assertNotEquals(before.rgba.toList(), after.rgba.toList())
        assertTrue("the draft is brighter", m(draft) > m(before) + 1.0)
        assertTrue("the full picture is brighter", m(after) > m(before) + 1.0)
    }
}
