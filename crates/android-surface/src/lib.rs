//! The editor's `SurfaceView` as a wgpu surface, so the photo is drawn by the GPU straight to the
//! screen (no copy of the pixels back to the CPU, no Android `Bitmap`, no recomposition).
//!
//! Kotlin hands the view's `android.view.Surface` to [`Java_ai_storyteller_lightcraft_engine_NativeSurface_attach`]
//! (JNI), which takes a reference on its `ANativeWindow` and returns a handle; the session then
//! [`take`]s the window by that handle and makes a [`wgpu::Surface`] of it ([`NativeWindow::create_surface`]).
//! The window's reference is released when the [`NativeWindow`] is dropped, after the surface made from
//! it (the caller keeps both together and drops the surface first).
//!
//! This is the one crate of the app with `unsafe` code: the JNI entry points, the NDK window calls and
//! wgpu's raw-handle surface. Everywhere else the workspace denies it. Off Android it compiles to stubs.
#![allow(unsafe_code)]
#![deny(clippy::unwrap_used, clippy::expect_used, clippy::panic)]

#[cfg(not(target_os = "android"))]
use lightcraft_gpu::wgpu;

#[cfg(target_os = "android")]
mod android {
    use std::collections::HashMap;
    use std::ptr::NonNull;
    use std::sync::{Mutex, PoisonError};

    use jni::JNIEnv;
    use jni::objects::{JClass, JObject};
    use jni::sys::jlong;
    use lightcraft_gpu::wgpu;
    use raw_window_handle::{AndroidDisplayHandle, AndroidNdkWindowHandle, RawDisplayHandle, RawWindowHandle};

    /// A reference on an `ANativeWindow` (released on drop).
    pub struct NativeWindow {
        ptr: NonNull<ndk_sys::ANativeWindow>,
    }

    // SAFETY: an ANativeWindow is reference counted and its functions may be called from any thread
    // (NDK documentation); we only read its size and hand it to the Vulkan driver.
    unsafe impl Send for NativeWindow {}
    // SAFETY: as above, no method takes `&mut`.
    unsafe impl Sync for NativeWindow {}

    impl Drop for NativeWindow {
        fn drop(&mut self) {
            // SAFETY: `ptr` holds the reference taken by `ANativeWindow_fromSurface`, released once.
            unsafe { ndk_sys::ANativeWindow_release(self.ptr.as_ptr()) }
        }
    }

    impl NativeWindow {
        /// The window's size in pixels.
        pub fn size(&self) -> (u32, u32) {
            // SAFETY: `ptr` is a live window (we hold a reference).
            let (w, h) = unsafe { (ndk_sys::ANativeWindow_getWidth(self.ptr.as_ptr()), ndk_sys::ANativeWindow_getHeight(self.ptr.as_ptr())) };
            (w.max(0) as u32, h.max(0) as u32)
        }

        /// A wgpu surface drawing into this window. It must be dropped before the window.
        pub fn create_surface(&self, instance: &wgpu::Instance) -> Result<wgpu::Surface<'static>, String> {
            let window = RawWindowHandle::AndroidNdk(AndroidNdkWindowHandle::new(self.ptr.cast()));
            let display = RawDisplayHandle::Android(AndroidDisplayHandle::new());
            let target = wgpu::SurfaceTargetUnsafe::RawHandle { raw_display_handle: Some(display), raw_window_handle: window };
            // SAFETY: the window outlives the surface: the caller keeps this `NativeWindow` and drops
            // the surface first (documented above; `ViewSurface` in the app does).
            unsafe { instance.create_surface_unsafe(target) }.map_err(|e| e.to_string())
        }
    }

    static WINDOWS: Mutex<Option<HashMap<i64, NativeWindow>>> = Mutex::new(None);
    static NEXT: std::sync::atomic::AtomicI64 = std::sync::atomic::AtomicI64::new(1);

    pub fn take(handle: i64) -> Option<NativeWindow> {
        WINDOWS.lock().unwrap_or_else(PoisonError::into_inner).as_mut()?.remove(&handle)
    }

    /// `NativeSurface.attach(surface: Surface): Long` — a reference on the surface's window, kept
    /// under the returned handle (0: none) until the session takes it or [`release`] drops it.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_storyteller_lightcraft_engine_NativeSurface_attach(env: JNIEnv<'_>, _class: JClass<'_>, surface: JObject<'_>) -> jlong {
        if surface.is_null() {
            return 0;
        }
        // SAFETY: `env` is the calling thread's JNI environment and `surface` a live android.view.Surface
        // reference for the duration of this call; the result holds its own reference on the window.
        let ptr = unsafe { ndk_sys::ANativeWindow_fromSurface(env.get_raw().cast(), surface.as_raw().cast()) };
        let Some(ptr) = NonNull::new(ptr) else {
            log::warn!("surface: the Surface has no native window");
            return 0;
        };
        let handle = NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        WINDOWS.lock().unwrap_or_else(PoisonError::into_inner).get_or_insert_with(HashMap::new).insert(handle, NativeWindow { ptr });
        handle
    }

    /// `NativeSurface.release(handle: Long)` — drop a window reference the session hasn't taken.
    #[unsafe(no_mangle)]
    pub extern "system" fn Java_ai_storyteller_lightcraft_engine_NativeSurface_release(_env: JNIEnv<'_>, _class: JClass<'_>, handle: jlong) {
        drop(take(handle));
    }
}

#[cfg(target_os = "android")]
pub use android::{NativeWindow, take};

/// Off Android: no native windows (the desktop and the tests never attach one).
#[cfg(not(target_os = "android"))]
pub struct NativeWindow(());

#[cfg(not(target_os = "android"))]
impl NativeWindow {
    pub fn size(&self) -> (u32, u32) {
        (0, 0)
    }

    pub fn create_surface(&self, _instance: &wgpu::Instance) -> Result<wgpu::Surface<'static>, String> {
        Err("no native windows off Android".into())
    }
}

#[cfg(not(target_os = "android"))]
pub fn take(_handle: i64) -> Option<NativeWindow> {
    None
}
