//! The editor's photo drawn by the GPU straight into the screen's `SurfaceView`.
//!
//! On Android the session creates one wgpu device at start ([`start`]) and hands it to the engine's
//! GPU renderer as its "window device" (`lightcraft_gpu::adopt_window_device`): a view render then
//! ends as a texture on that device ([`lightcraft_gpu::DisplayFrame`]) and [`Presenter::present`]
//! draws it into the surface with one render pass — fitted, zoomed and moved as the editor shows
//! the photo, and for a side-by-side comparison cut at a line between the "before" texture and the
//! "after" one. The pixels never come back to the CPU, never become an Android `Bitmap`, and the
//! Compose UI does not recompose for a new picture.
//!
//! When a render can't stay on the GPU (the CPU renderer, a picture with a creative effect, a
//! diagnostic overlay) its pixels are uploaded to a texture of the presenter instead (CPU → GPU,
//! one copy) and drawn the same way. Without a usable GPU nothing here is used: the app shows the
//! rendered pixels as before.

use std::sync::OnceLock;
use std::time::Instant;

use lightcraft_gpu::wgpu;

/// The device the view is drawn with (and, when adopted, the engine renders on).
pub(crate) struct SharedGpu {
    pub instance: wgpu::Instance,
    pub adapter: wgpu::Adapter,
    pub device: wgpu::Device,
    pub queue: wgpu::Queue,
    pub info: wgpu::AdapterInfo,
    /// `Ok`: the engine renders on this device; `Err`: why it renders elsewhere (its own device or the CPU).
    pub adopted: Result<(), String>,
    /// The view's drawing, built as the app starts for the formats a phone's window takes, so the first picture
    /// shown doesn't wait for a shader's compile.
    warm: Vec<Pipeline>,
}

static SHARED: OnceLock<Result<SharedGpu, String>> = OnceLock::new();

/// `LIGHTCRAFT_VIEW_HEADLESS=1`: the view's device exists off Android too, drawing into a texture instead of a
/// window ([`Presenter::attach_offscreen`]): for the host tests of the live preview (with
/// `LIGHTCRAFT_GPU_ALLOW_SOFTWARE=1`, on Mesa lavapipe). The app never sets it.
fn headless() -> bool {
    std::env::var("LIGHTCRAFT_VIEW_HEADLESS").is_ok_and(|v| v == "1")
}

fn software_allowed() -> bool {
    std::env::var("LIGHTCRAFT_GPU_ALLOW_SOFTWARE").is_ok_and(|v| matches!(v.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes" | "on"))
}

/// Create the shared device on a background thread (Android only). Until it is ready (and the
/// engine's kernels are built on it) renders take the CPU path, never waiting.
pub(crate) fn start() {
    if !(cfg!(target_os = "android") || headless()) || lightcraft_gpu::env_off_reason().is_some() || SHARED.get().is_some() {
        return;
    }
    lightcraft_gpu::set_window_device_pending(true);
    let spawned = std::thread::Builder::new().name("lc-view-gpu".into()).spawn(|| {
        let _ = shared();
    });
    if spawned.is_err() {
        lightcraft_gpu::set_window_device_pending(false);
    }
}

/// The shared device (created on first call; `None` without a usable GPU).
pub(crate) fn shared() -> Option<&'static SharedGpu> {
    if !(cfg!(target_os = "android") || headless()) {
        return None;
    }
    SHARED
        .get_or_init(|| {
            let r = create();
            if let Err(why) = &r {
                log::warn!("view: no GPU device for the view ({why})");
                lightcraft_gpu::set_window_device_pending(false);
            }
            r
        })
        .as_ref()
        .ok()
}

/// Why the view has no device of its own (`None`: it has one, or it was never tried).
pub(crate) fn shared_error() -> Option<String> {
    SHARED.get().and_then(|r| r.as_ref().err().cloned())
}

fn create() -> Result<SharedGpu, String> {
    let backends = lightcraft_gpu::backend::compute_backends().ok_or("GPU rendering is off")?;
    let mut desc = wgpu::InstanceDescriptor::new_without_display_handle();
    desc.backends = backends;
    desc.flags = lightcraft_gpu::backend::instance_flags_from_env(desc.flags);
    let instance = wgpu::Instance::new(desc);
    let adapter = lightcraft_gpu::backend::pick_adapter(&instance, backends)?;
    let info = adapter.get_info();
    if info.device_type == wgpu::DeviceType::Cpu && !software_allowed() {
        return Err(format!("software adapter ({}) skipped", info.name));
    }
    let limits = adapter.limits();
    let (device, queue) =
        pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor { label: Some("lightcraft view"), required_limits: limits, ..Default::default() }))
            .map_err(|e| format!("{}: device creation failed ({e})", info.name))?;
    log::info!("view: {} ({:?}), driver {} {}", info.name, info.backend, info.driver, info.driver_info);
    // the engine's kernels are built on it here (a few hundred ms to a few seconds, this thread)
    let adopted = lightcraft_gpu::adopt_window_device(device.clone(), queue.clone(), info.clone());
    if let Err(why) = &adopted {
        log::warn!("view: the engine renders elsewhere ({why}); frames are uploaded");
    }
    let warm = [wgpu::TextureFormat::Rgba8Unorm, wgpu::TextureFormat::Rgba8UnormSrgb].map(|f| build_pipeline(&device, f)).into();
    Ok(SharedGpu { instance, adapter, device, queue, info, adopted, warm })
}

/// How the editor shows the photo: as Compose places its image (fitted, centred), zoomed about the
/// view's centre, moved; `split` ≥ 0 cuts it at that fraction of the photo's width, the "before"
/// picture to the left of it.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct ViewTransform {
    pub zoom: f32,
    pub pan_x: f32,
    pub pan_y: f32,
    /// The swipe to a neighbouring photo, added to `pan_x`.
    pub swipe: f32,
    /// The line of a side-by-side comparison, 0..1 of the photo's width; negative: none.
    pub split: f32,
    /// The view's background, `0xAARRGGBB`.
    pub background: u32,
}

impl Default for ViewTransform {
    fn default() -> Self {
        ViewTransform { zoom: 1.0, pan_x: 0.0, pan_y: 0.0, swipe: 0.0, split: -1.0, background: 0xFF00_0000 }
    }
}

/// A picture on the device to draw.
struct Slot {
    texture: wgpu::Texture,
    width: u32,
    height: u32,
    /// The texture was made by the presenter from pixels (it may be reused for the next upload).
    owned: bool,
}

/// The surface and the window it draws into (declared in this order: the surface is dropped first).
struct Attached {
    target: Target,
    config: wgpu::SurfaceConfiguration,
    /// The swap chain stores sRGB-encoded values only through an sRGB format: decode in the shader.
    decode: bool,
}

/// Where the view is drawn.
enum Target {
    /// The screen: the `TextureView`'s window.
    Window { surface: wgpu::Surface<'static>, _window: lightcraft_android_surface::NativeWindow },
    /// A texture (the host tests): what would be on screen, read back with [`Presenter::read_presented`].
    Offscreen(wgpu::Texture),
}

#[derive(Clone)]
struct Pipeline {
    pipeline: wgpu::RenderPipeline,
    layout: wgpu::BindGroupLayout,
    sampler: wgpu::Sampler,
    uniforms: wgpu::Buffer,
    format: wgpu::TextureFormat,
}

/// What the last [`Presenter::present`] took.
#[derive(Debug, Clone, Copy, Default)]
pub(crate) struct PresentTiming {
    pub upload_ms: f32,
    pub present_ms: f32,
}

#[derive(Default)]
pub(crate) struct Presenter {
    attached: Option<Attached>,
    pipeline: Option<Pipeline>,
    after: Option<Slot>,
    before: Option<Slot>,
    pub transform: ViewTransform,
    /// The photo the "after" slot shows (for a snapshot).
    pub photo: u64,
    pub last_upload_ms: f32,
    /// Pictures handed to the screen since the surface was attached (`queue.present` done).
    pub presented: u64,
    /// Why the last [`Presenter::present`] drew nothing (`None`: it drew).
    pub last_failure: Option<String>,
}

const SHADER: &str = r#"
struct U { v: array<vec4<f32>, 5> };
@group(0) @binding(0) var<uniform> u: U;
@group(0) @binding(1) var samp: sampler;
@group(0) @binding(2) var after_tex: texture_2d<f32>;
@group(0) @binding(3) var before_tex: texture_2d<f32>;

@vertex
fn vs(@builtin(vertex_index) i: u32) -> @builtin(position) vec4<f32> {
    let x = f32((i << 1u) & 2u);
    let y = f32(i & 2u);
    return vec4<f32>(x * 2.0 - 1.0, 1.0 - y * 2.0, 0.0, 1.0);
}

fn decode(c: vec3<f32>) -> vec3<f32> {
    let lo = c / 12.92;
    let hi = pow((c + 0.055) / 1.055, vec3<f32>(2.4));
    return select(hi, lo, c <= vec3<f32>(0.04045));
}

@fragment
fn fs(@builtin(position) pos: vec4<f32>) -> @location(0) vec4<f32> {
    // v0: origin.xy, size.zw of the fitted photo; v1: centre.xy, offset.zw; v2: zoom, split, decode, -; v3: background
    let origin = u.v[0].xy;
    let size = u.v[0].zw;
    let centre = u.v[1].xy;
    let offset = u.v[1].zw;
    let zoom = u.v[2].x;
    let split = u.v[2].y;
    let q = (pos.xy - centre - offset) / zoom + centre;
    let uv = (q - origin) / size;
    var c = u.v[3];
    if (all(uv >= vec2<f32>(0.0)) && all(uv <= vec2<f32>(1.0))) {
        if (split >= 0.0 && uv.x < split) {
            c = textureSampleLevel(before_tex, samp, uv, 0.0);
        } else {
            c = textureSampleLevel(after_tex, samp, uv, 0.0);
        }
        c.a = 1.0;
    }
    if (u.v[2].z > 0.5) {
        c = vec4<f32>(decode(c.rgb), c.a);
    }
    return c;
}
"#;

impl Presenter {
    pub fn is_attached(&self) -> bool {
        self.attached.is_some()
    }

    /// Draw into the window kept under `handle` (`NativeSurface.attach`), `width × height` pixels.
    pub fn attach(&mut self, handle: i64, width: u32, height: u32) -> Result<String, String> {
        self.detach();
        let window = lightcraft_android_surface::take(handle).ok_or("no such window")?;
        let gpu = shared().ok_or_else(|| shared_error().unwrap_or_else(|| "no GPU".into()))?;
        let surface = window.create_surface(&gpu.instance)?;
        let caps = surface.get_capabilities(&gpu.adapter);
        let format = caps
            .formats
            .iter()
            .copied()
            .find(|f| matches!(f, wgpu::TextureFormat::Rgba8Unorm | wgpu::TextureFormat::Bgra8Unorm))
            .or_else(|| caps.formats.first().copied())
            .ok_or("the surface offers no format")?;
        let (ww, wh) = window.size();
        let config = wgpu::SurfaceConfiguration {
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            format,
            width: width.max(ww).max(1),
            height: height.max(wh).max(1),
            // vsync: one picture per refresh of the screen, the render thread waits for it
            present_mode: wgpu::PresentMode::Fifo,
            desired_maximum_frame_latency: 2,
            alpha_mode: caps.alpha_modes.first().copied().unwrap_or(wgpu::CompositeAlphaMode::Auto),
            view_formats: vec![],
            color_space: wgpu::SurfaceColorSpace::Auto,
        };
        // (the surface's errors stay the surface's: caught here, never the engine's device handler's)
        let scope = gpu.device.push_error_scope(wgpu::ErrorFilter::Validation);
        surface.configure(&gpu.device, &config);
        if let Some(e) = pollster::block_on(scope.pop()) {
            return Err(format!("surface configuration refused: {e}"));
        }
        let decode = format.is_srgb();
        if self.pipeline.as_ref().is_none_or(|p| p.format != format) {
            self.pipeline = Some(gpu.warm.iter().find(|p| p.format == format).cloned().unwrap_or_else(|| build_pipeline(&gpu.device, format)));
        }
        self.attached = Some(Attached { target: Target::Window { surface, _window: window }, config, decode });
        self.presented = 0;
        Ok(describe(gpu))
    }

    /// Draw into a `width × height` texture instead of a window (the host tests).
    pub fn attach_offscreen(&mut self, width: u32, height: u32) -> Result<String, String> {
        self.detach();
        let gpu = shared().ok_or_else(|| shared_error().unwrap_or_else(|| "no GPU".into()))?;
        let format = wgpu::TextureFormat::Rgba8Unorm;
        let texture = gpu.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("lightcraft offscreen view"),
            size: wgpu::Extent3d { width: width.max(1), height: height.max(1), depth_or_array_layers: 1 },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format,
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
        });
        let config = wgpu::SurfaceConfiguration {
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            format,
            width: width.max(1),
            height: height.max(1),
            present_mode: wgpu::PresentMode::Fifo,
            desired_maximum_frame_latency: 2,
            alpha_mode: wgpu::CompositeAlphaMode::Auto,
            view_formats: vec![],
            color_space: wgpu::SurfaceColorSpace::Auto,
        };
        if self.pipeline.as_ref().is_none_or(|p| p.format != format) {
            self.pipeline = Some(gpu.warm.iter().find(|p| p.format == format).cloned().unwrap_or_else(|| build_pipeline(&gpu.device, format)));
        }
        self.attached = Some(Attached { target: Target::Offscreen(texture), config, decode: false });
        self.presented = 0;
        Ok(describe(gpu))
    }

    /// What the last present put on the (offscreen) screen, as pixels. `None`: drawing into a window.
    pub fn read_presented(&self) -> Option<lightcraft_raster::Rgba8> {
        let gpu = shared()?;
        let a = self.attached.as_ref()?;
        let Target::Offscreen(t) = &a.target else { return None };
        lightcraft_gpu::read_texture(&gpu.device, &gpu.queue, t, a.config.width as usize, a.config.height as usize).ok()
    }

    pub fn resize(&mut self, width: u32, height: u32) {
        let Some(gpu) = shared() else { return };
        if let Some(a) = &mut self.attached
            && width > 0
            && height > 0
            && (a.config.width, a.config.height) != (width, height)
        {
            a.config.width = width;
            a.config.height = height;
            let Target::Window { surface, .. } = &a.target else { return };
            let scope = gpu.device.push_error_scope(wgpu::ErrorFilter::Validation);
            surface.configure(&gpu.device, &a.config);
            if let Some(e) = pollster::block_on(scope.pop()) {
                log::warn!("view: resize refused ({e})");
            }
        }
    }

    /// Stop drawing (the `SurfaceView`'s surface is being destroyed: returns once it is let go).
    pub fn detach(&mut self) {
        if self.attached.take().is_some()
            && let Some(gpu) = shared()
        {
            let _ = gpu.device.poll(wgpu::PollType::wait_indefinitely());
        }
    }

    /// Forget the pictures (another photo is opened).
    pub fn clear(&mut self) {
        self.after = None;
        self.before = None;
    }

    pub fn clear_before(&mut self) {
        self.before = None;
    }

    /// Show `frame` (a texture the engine rendered on the shared device).
    pub fn set_frame(&mut self, frame: lightcraft_gpu::DisplayFrame, before: bool) {
        let slot = Slot { width: frame.width as u32, height: frame.height as u32, texture: frame.texture, owned: false };
        if before { self.before = Some(slot) } else { self.after = Some(slot) }
    }

    /// Show `img` (pixels: the CPU's render, or one with an effect drawn on the CPU): one upload.
    pub fn set_pixels(&mut self, img: &lightcraft_raster::Rgba8, before: bool) {
        let Some(gpu) = shared() else { return };
        let started = Instant::now();
        let (w, h) = (img.width as u32, img.height as u32);
        if w == 0 || h == 0 {
            return;
        }
        let reuse = if before { self.before.take() } else { self.after.take() };
        let texture = match reuse {
            Some(s) if s.owned && (s.width, s.height) == (w, h) => s.texture,
            _ => gpu.device.create_texture(&wgpu::TextureDescriptor {
                label: Some("lightcraft view pixels"),
                size: wgpu::Extent3d { width: w, height: h, depth_or_array_layers: 1 },
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format: wgpu::TextureFormat::Rgba8Unorm,
                usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST | wgpu::TextureUsages::COPY_SRC,
                view_formats: &[],
            }),
        };
        let bytes: &[u8] = bytemuck::cast_slice(&img.data);
        gpu.queue.write_texture(
            wgpu::TexelCopyTextureInfo { texture: &texture, mip_level: 0, origin: wgpu::Origin3d::ZERO, aspect: wgpu::TextureAspect::All },
            bytes,
            wgpu::TexelCopyBufferLayout { offset: 0, bytes_per_row: Some(w * 4), rows_per_image: Some(h) },
            wgpu::Extent3d { width: w, height: h, depth_or_array_layers: 1 },
        );
        let slot = Slot { texture, width: w, height: h, owned: true };
        if before {
            self.before = Some(slot)
        } else {
            self.after = Some(slot)
        }
        self.last_upload_ms = started.elapsed().as_secs_f32() * 1e3;
    }

    /// The size of the picture shown ("after").
    /// Draw the picture(s) into the surface and show them at the next refresh. `false`: nothing to
    /// draw into (or with).
    pub fn present(&mut self) -> Option<PresentTiming> {
        let gpu = shared()?;
        // a surface's error (a window going away) is caught here, never reaches the engine's device
        let scope = gpu.device.push_error_scope(wgpu::ErrorFilter::Validation);
        let shown = self.draw(gpu);
        if let Some(e) = pollster::block_on(scope.pop()) {
            log::warn!("view: drawing refused ({e})");
            self.last_failure = Some(format!("drawing refused: {e}"));
            return None;
        }
        match &shown {
            Ok(t) => {
                self.presented += 1;
                self.last_failure = None;
                Some(*t)
            }
            Err(why) => {
                self.last_failure = Some(why.clone());
                None
            }
        }
    }

    fn draw(&mut self, gpu: &SharedGpu) -> Result<PresentTiming, String> {
        let started = Instant::now();
        let attached = self.attached.as_mut().ok_or("no surface attached")?;
        let pipeline = self.pipeline.as_ref().ok_or("no pipeline")?;
        let after = self.after.as_ref().ok_or("no picture yet")?;
        // the window's next picture, or the offscreen texture
        let frame = match &attached.target {
            Target::Window { surface, .. } => Some(match surface.get_current_texture() {
                wgpu::CurrentSurfaceTexture::Success(t) | wgpu::CurrentSurfaceTexture::Suboptimal(t) => t,
                wgpu::CurrentSurfaceTexture::Outdated | wgpu::CurrentSurfaceTexture::Lost => {
                    // (the window changed: rotation, back from the background) configured again
                    surface.configure(&gpu.device, &attached.config);
                    match surface.get_current_texture() {
                        wgpu::CurrentSurfaceTexture::Success(t) | wgpu::CurrentSurfaceTexture::Suboptimal(t) => t,
                        other => return Err(format!("no picture from the window after configuring it again ({})", surface_state(&other))),
                    }
                }
                other => return Err(format!("no picture from the window ({})", surface_state(&other))),
            }),
            Target::Offscreen(_) => None,
        };
        let (sw, sh) = (attached.config.width as f32, attached.config.height as f32);
        let t = self.transform;
        let (iw, ih) = (after.width as f32, after.height as f32);
        // as Compose's ContentScale.Fit with Alignment.Center places the image (rounded to pixels)
        let fit = (sw / iw).min(sh / ih);
        let (w, h) = ((iw * fit).round(), (ih * fit).round());
        let (ox, oy) = (((sw - w) / 2.0).round(), ((sh - h) / 2.0).round());
        let bg = t.background;
        let channel = |shift: u32| ((bg >> shift) & 0xFF) as f32 / 255.0;
        let split = if self.before.is_some() { t.split } else { -1.0 };
        let u: [f32; 20] = [
            ox,
            oy,
            w,
            h,
            sw / 2.0,
            sh / 2.0,
            t.pan_x + t.swipe,
            t.pan_y,
            t.zoom.max(0.01),
            split,
            if attached.decode { 1.0 } else { 0.0 },
            0.0,
            // the background is display sRGB too (decoded with the picture when the format needs it)
            channel(16),
            channel(8),
            channel(0),
            1.0,
            0.0,
            0.0,
            0.0,
            0.0,
        ];
        gpu.queue.write_buffer(&pipeline.uniforms, 0, bytemuck::cast_slice(&u));
        let after_view = after.texture.create_view(&wgpu::TextureViewDescriptor::default());
        let before_view = self.before.as_ref().map(|b| b.texture.create_view(&wgpu::TextureViewDescriptor::default()));
        let bind = gpu.device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("view"),
            layout: &pipeline.layout,
            entries: &[
                wgpu::BindGroupEntry { binding: 0, resource: pipeline.uniforms.as_entire_binding() },
                wgpu::BindGroupEntry { binding: 1, resource: wgpu::BindingResource::Sampler(&pipeline.sampler) },
                wgpu::BindGroupEntry { binding: 2, resource: wgpu::BindingResource::TextureView(&after_view) },
                wgpu::BindGroupEntry { binding: 3, resource: wgpu::BindingResource::TextureView(before_view.as_ref().unwrap_or(&after_view)) },
            ],
        });
        let target = match (&frame, &attached.target) {
            (Some(f), _) => f.texture.create_view(&wgpu::TextureViewDescriptor::default()),
            (None, Target::Offscreen(t)) => t.create_view(&wgpu::TextureViewDescriptor::default()),
            (None, Target::Window { .. }) => return Err("no picture from the window".into()),
        };
        let mut enc = gpu.device.create_command_encoder(&wgpu::CommandEncoderDescriptor { label: Some("view") });
        {
            let mut pass = enc.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("view"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &target,
                    depth_slice: None,
                    resolve_target: None,
                    ops: wgpu::Operations { load: wgpu::LoadOp::Clear(wgpu::Color::BLACK), store: wgpu::StoreOp::Store },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
                multiview_mask: None,
            });
            pass.set_pipeline(&pipeline.pipeline);
            pass.set_bind_group(0, &bind, &[]);
            pass.draw(0..3, 0..1);
        }
        gpu.queue.submit([enc.finish()]);
        if let Some(frame) = frame {
            gpu.queue.present(frame);
        }
        Ok(PresentTiming { upload_ms: std::mem::take(&mut self.last_upload_ms), present_ms: started.elapsed().as_secs_f32() * 1e3 })
    }

    /// The "after" picture's pixels (read back once a gesture is over, for the tools that look at
    /// the photo: face detection, the versions page). Waits for the GPU.
    pub fn snapshot(&self) -> Option<lightcraft_raster::Rgba8> {
        let gpu = shared()?;
        let s = self.after.as_ref()?;
        lightcraft_gpu::read_texture(&gpu.device, &gpu.queue, &s.texture, s.width as usize, s.height as usize).ok()
    }
}

/// "Mali-G715 (Vulkan)", and how the engine renders.
pub(crate) fn describe(gpu: &SharedGpu) -> String {
    match &gpu.adopted {
        Ok(()) => format!("{} ({:?})", gpu.info.name, gpu.info.backend),
        Err(why) => format!("{} ({:?}) — engine: {why}", gpu.info.name, gpu.info.backend),
    }
}

fn build_pipeline(device: &wgpu::Device, format: wgpu::TextureFormat) -> Pipeline {
    let module = device.create_shader_module(wgpu::ShaderModuleDescriptor { label: Some("view"), source: wgpu::ShaderSource::Wgsl(SHADER.into()) });
    let texture = |binding| wgpu::BindGroupLayoutEntry {
        binding,
        visibility: wgpu::ShaderStages::FRAGMENT,
        ty: wgpu::BindingType::Texture {
            sample_type: wgpu::TextureSampleType::Float { filterable: true },
            view_dimension: wgpu::TextureViewDimension::D2,
            multisampled: false,
        },
        count: None,
    };
    let layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
        label: Some("view"),
        entries: &[
            wgpu::BindGroupLayoutEntry {
                binding: 0,
                visibility: wgpu::ShaderStages::FRAGMENT,
                ty: wgpu::BindingType::Buffer { ty: wgpu::BufferBindingType::Uniform, has_dynamic_offset: false, min_binding_size: None },
                count: None,
            },
            wgpu::BindGroupLayoutEntry {
                binding: 1,
                visibility: wgpu::ShaderStages::FRAGMENT,
                ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                count: None,
            },
            texture(2),
            texture(3),
        ],
    });
    let pl = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor { label: Some("view"), bind_group_layouts: &[Some(&layout)], immediate_size: 0 });
    let pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
        label: Some("view"),
        layout: Some(&pl),
        vertex: wgpu::VertexState { module: &module, entry_point: Some("vs"), buffers: &[], compilation_options: Default::default() },
        fragment: Some(wgpu::FragmentState {
            module: &module,
            entry_point: Some("fs"),
            targets: &[Some(wgpu::ColorTargetState { format, blend: None, write_mask: wgpu::ColorWrites::ALL })],
            compilation_options: Default::default(),
        }),
        primitive: wgpu::PrimitiveState::default(),
        depth_stencil: None,
        multisample: wgpu::MultisampleState::default(),
        multiview_mask: None,
        cache: None,
    });
    let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
        label: Some("view"),
        mag_filter: wgpu::FilterMode::Linear,
        min_filter: wgpu::FilterMode::Linear,
        ..Default::default()
    });
    let uniforms = device.create_buffer(&wgpu::BufferDescriptor {
        label: Some("view"),
        size: 80,
        usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
        mapped_at_creation: false,
    });
    Pipeline { pipeline, layout, sampler, uniforms, format }
}

/// A window's answer that gave no picture, for the render timings.
fn surface_state(s: &wgpu::CurrentSurfaceTexture) -> &'static str {
    match s {
        wgpu::CurrentSurfaceTexture::Success(_) | wgpu::CurrentSurfaceTexture::Suboptimal(_) => "ready",
        wgpu::CurrentSurfaceTexture::Timeout => "timed out",
        wgpu::CurrentSurfaceTexture::Occluded => "hidden",
        wgpu::CurrentSurfaceTexture::Outdated => "outdated",
        wgpu::CurrentSurfaceTexture::Lost => "lost",
        _ => "unavailable",
    }
}
