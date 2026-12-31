// Red eye on the finished picture, in place: the reference's `recolor` under each eye's mask
// (`lightcraft_pipeline::redeye`: `Fix::alpha`, `apply_rgba8`; `redeye_ref::recolor`).
// Bindings: img (packed RGBA8 output, in its output encoding), grid (every eye's opacities, one after another).
// P[0] = pixels, P[1] = width, P[2] = eyes, then PUPIL_WORDS per eye (`Fix::words`): the affine output pixel →
// photo pixels (6), the pupil's centre (2), 1 / pupil size, darken, the grid's x0, y0, width, height, offset.

fn pupil_grid(o: u32, x: f32, y: f32) -> f32 {
    let fx = x - pf(o + 10u) - 0.5;
    let fy = y - pf(o + 11u) - 0.5;
    let gw = pf(o + 12u);
    let gh = pf(o + 13u);
    let base = u32(pf(o + 14u));
    let ix = floor(fx);
    let iy = floor(fy);
    let tx = fx - ix;
    let ty = fy - iy;
    var s = 0.0;
    for (var k = 0u; k < 4u; k++) {
        let gx = ix + f32(k & 1u);
        let gy = iy + f32(k >> 1u);
        if (gx < 0.0 || gy < 0.0 || gx >= gw || gy >= gh) {
            continue;
        }
        let wgt = select(1.0 - tx, tx, (k & 1u) == 1u) * select(1.0 - ty, ty, (k >> 1u) == 1u);
        if (wgt == 0.0) {
            continue;
        }
        s += wgt * grid[base + u32(gy) * u32(gw) + u32(gx)];
    }
    return s;
}

@compute @workgroup_size(256)
fn pupil_k(@builtin(global_invocation_id) gid: vec3<u32>, @builtin(num_workgroups) nw: vec3<u32>) {
    let i = lin_index(gid, nw);
    if (i >= pu(0u)) {
        return;
    }
    let x = f32(i % pu(1u)) + 0.5;
    let y = f32(i / pu(1u)) + 0.5;
    let px = img[i];
    var c = vec3<f32>(f32(px & 255u), f32((px >> 8u) & 255u), f32((px >> 16u) & 255u));
    var touched = false;
    for (var e = 0u; e < pu(2u); e++) {
        let o = 3u + e * PUPIL_WORDS;
        let gx = x * pf(o) + y * pf(o + 2u) + pf(o + 4u);
        let gy = x * pf(o + 1u) + y * pf(o + 3u) + pf(o + 5u);
        let qx = pf(o + 6u) + (gx - pf(o + 6u)) * pf(o + 8u);
        let qy = pf(o + 7u) + (gy - pf(o + 7u)) * pf(o + 8u);
        let a = pupil_grid(o, qx, qy);
        if (a <= 0.0) {
            continue;
        }
        let neutral = min(c.y, c.z) * 0.5 + max(c.y, c.z) * 0.5;
        let lum = 0.299 * c.x + 0.587 * c.y + 0.114 * c.z;
        let highlight = clamp((min(c.y, c.z) - 170.0) / 50.0, 0.0, 1.0);
        let aim = (neutral * pf(o + 9u)) * (1.0 - highlight) + lum * highlight;
        c = floor(clamp(c * (1.0 - a) + vec3<f32>(aim) * a, vec3<f32>(0.0), vec3<f32>(255.0)));
        touched = true;
    }
    if (!touched) {
        return;
    }
    img[i] = u32(c.x) | (u32(c.y) << 8u) | (u32(c.z) << 16u) | (px & 0xff000000u);
}
