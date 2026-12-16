package tv.purple.xp

/**
 * The video filter maths, written once and turned into either AGSL (RuntimeShader, Android 13+)
 * or GLSL ES (our own GL pass, older Android).
 *
 * The body works in pixel coordinates `p` and only reaches the outside world through four
 * functions each dialect supplies: SRC(p) the video colour, OVL(p) the overlay layer colour,
 * GRAD(t) the gradient map colour at 0..1, and MONO(t) the monotone ramp at 0..1.
 *
 * Every filter is skipped when its amount is 0, so an unused filter costs one branch.
 */
object FilterShader {

    /** Uniforms each filter owns: amount -1..1 (or 0..1), tone range low, tone range high. */
    val FILTER_UNIFORMS = FilterDefs.FILTERS.map { "f_" + it.key }

    /** Shared helpers and main body. Uses vec types, which AGSL accepts as aliases. */
    private val BODY = """
const vec3 LW = vec3(0.299, 0.587, 0.114);

float bandw(vec3 f, float L) {
    return smoothstep(f.y - 0.15, f.y, L) * (1.0 - smoothstep(f.z, f.z + 0.15, L));
}
float lum3(vec3 c) { return dot(c, LW); }
// Arithmetic hash (Dave Hoskins), much cheaper on phone GPUs than the classic fract(sin()) one.
float hash(vec2 q) { vec3 p3 = fract(vec3(q.x, q.y, q.x) * 0.1031); p3 += dot(p3, p3.yzx + 33.33); return fract((p3.x + p3.y) * p3.z); }

vec3 rgb2hsv(vec3 c) {
    vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
    vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
    vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
    float d = q.x - min(q.w, q.y);
    float e = 1.0e-10;
    return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
}
vec3 hsv2rgb(vec3 c) {
    vec3 p = abs(fract(c.xxx + vec3(1.0, 2.0 / 3.0, 1.0 / 3.0)) * 6.0 - 3.0);
    return c.z * mix(vec3(1.0), clamp(p - 1.0, 0.0, 1.0), c.y);
}

// Photoshop's non-separable blend helpers.
vec3 clipColor(vec3 c) {
    float l = lum3(c);
    float n = min(c.r, min(c.g, c.b));
    float x = max(c.r, max(c.g, c.b));
    if (n < 0.0) c = l + (c - l) * l / max(l - n, 1.0e-5);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / max(x - l, 1.0e-5);
    return c;
}
vec3 setLum(vec3 c, float l) { return clipColor(c + (l - lum3(c))); }
float sat3(vec3 c) { return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b)); }
vec3 setSat(vec3 c, float s) {
    float mn = min(c.r, min(c.g, c.b));
    float mx = max(c.r, max(c.g, c.b));
    float d = mx - mn;
    if (d <= 1.0e-5) return vec3(0.0);
    return (c - mn) * s / d;
}

float burn(float b, float s) { return s <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b) / s); }
float dodge(float b, float s) { return s >= 1.0 ? 1.0 : min(1.0, b / (1.0 - s)); }
float softl(float b, float s) {
    float d = b <= 0.25 ? ((16.0 * b - 12.0) * b + 4.0) * b : sqrt(b);
    return s <= 0.5 ? b - (1.0 - 2.0 * s) * b * (1.0 - b) : b + (2.0 * s - 1.0) * (d - b);
}
float hardl(float b, float s) { return s <= 0.5 ? b * 2.0 * s : 1.0 - (1.0 - b) * (1.0 - (2.0 * s - 1.0)); }
float vivid(float b, float s) { return s <= 0.5 ? burn(b, 2.0 * s) : dodge(b, 2.0 * s - 1.0); }
float pinl(float b, float s) { return s <= 0.5 ? min(b, 2.0 * s) : max(b, 2.0 * s - 1.0); }

vec3 blendMode(vec3 b, vec3 s, float m) {
    if (m < 1.5) return s;                                   // 0 Normal, 1 Dissolve (handled by caller)
    if (m < 2.5) return min(b, s);                           // 2 Darken
    if (m < 3.5) return b * s;                               // 3 Multiply
    if (m < 4.5) return vec3(burn(b.r, s.r), burn(b.g, s.g), burn(b.b, s.b));   // 4 Color Burn
    if (m < 5.5) return max(b + s - 1.0, 0.0);               // 5 Linear Burn
    if (m < 6.5) return lum3(s) < lum3(b) ? s : b;           // 6 Darker Color
    if (m < 7.5) return max(b, s);                           // 7 Lighten
    if (m < 8.5) return 1.0 - (1.0 - b) * (1.0 - s);         // 8 Screen
    if (m < 9.5) return vec3(dodge(b.r, s.r), dodge(b.g, s.g), dodge(b.b, s.b)); // 9 Color Dodge
    if (m < 10.5) return min(b + s, 1.0);                    // 10 Linear Dodge (Add)
    if (m < 11.5) return lum3(s) > lum3(b) ? s : b;          // 11 Lighter Color
    if (m < 12.5) return vec3(hardl(s.r, b.r), hardl(s.g, b.g), hardl(s.b, b.b)); // 12 Overlay
    if (m < 13.5) return vec3(softl(b.r, s.r), softl(b.g, s.g), softl(b.b, s.b)); // 13 Soft Light
    if (m < 14.5) return vec3(hardl(b.r, s.r), hardl(b.g, s.g), hardl(b.b, s.b)); // 14 Hard Light
    if (m < 15.5) return vec3(vivid(b.r, s.r), vivid(b.g, s.g), vivid(b.b, s.b)); // 15 Vivid Light
    if (m < 16.5) return clamp(b + 2.0 * s - 1.0, 0.0, 1.0); // 16 Linear Light
    if (m < 17.5) return vec3(pinl(b.r, s.r), pinl(b.g, s.g), pinl(b.b, s.b));    // 17 Pin Light
    if (m < 18.5) return step(1.0, b + s);                   // 18 Hard Mix
    if (m < 19.5) return abs(b - s);                         // 19 Difference
    if (m < 20.5) return b + s - 2.0 * b * s;                // 20 Exclusion
    if (m < 21.5) return max(b - s, 0.0);                    // 21 Subtract
    if (m < 22.5) return min(b / max(s, vec3(1.0e-4)), 1.0); // 22 Divide
    if (m < 23.5) return setLum(setSat(s, sat3(b)), lum3(b)); // 23 Hue
    if (m < 24.5) return setLum(setSat(b, sat3(s)), lum3(b)); // 24 Saturation
    if (m < 25.5) return setLum(s, lum3(b));                 // 25 Color
    return setLum(b, lum3(s));                               // 26 Luminosity
}

float lumAt(vec2 q) { return lum3(SRC(q)); }

// Colour mixer: one value per colour (A: red, orange, yellow, green; B: aqua, blue, purple,
// magenta), blended between the two nearest colours for hue h in degrees.
float hslPick(vec4 A, vec4 B, float h) {
    if (h < 30.0) return mix(A.x, A.y, h / 30.0);
    if (h < 60.0) return mix(A.y, A.z, (h - 30.0) / 30.0);
    if (h < 120.0) return mix(A.z, A.w, (h - 60.0) / 60.0);
    if (h < 180.0) return mix(A.w, B.x, (h - 120.0) / 60.0);
    if (h < 240.0) return mix(B.x, B.y, (h - 180.0) / 60.0);
    if (h < 270.0) return mix(B.y, B.z, (h - 240.0) / 30.0);
    if (h < 300.0) return mix(B.z, B.w, (h - 270.0) / 30.0);
    return mix(B.w, A.x, (h - 300.0) / 60.0);
}

// 3D LUT, stored as uLutN slices side by side: blue picks the slice, red and green the pixel.
vec3 lutSlice(vec2 rg, float b, float n) {
    vec2 i0 = floor(rg);
    vec2 i1 = min(i0 + 1.0, vec2(n - 1.0));
    vec2 f = rg - i0;
    float ox = b * n + 0.5;
    vec3 c00 = LUTAT(vec2(ox + i0.x, i0.y + 0.5));
    vec3 c10 = LUTAT(vec2(ox + i1.x, i0.y + 0.5));
    vec3 c01 = LUTAT(vec2(ox + i0.x, i1.y + 0.5));
    vec3 c11 = LUTAT(vec2(ox + i1.x, i1.y + 0.5));
    return mix(mix(c00, c10, f.x), mix(c01, c11, f.x), f.y);
}
vec3 lut3(vec3 c) {
    float n = uLutN;
    vec3 s = clamp(c, 0.0, 1.0) * (n - 1.0);
    float b0 = floor(s.b);
    float b1 = min(b0 + 1.0, n - 1.0);
    return mix(lutSlice(s.rg, b0, n), lutSlice(s.rg, b1, n), s.b - b0);
}

// Tone curves: 256 levels, read between two neighbouring levels.
vec3 curveAt(float t) {
    float x = clamp(t, 0.0, 1.0) * 255.0;
    float i = floor(x);
    return mix(CURVE(i), CURVE(min(i + 1.0, 255.0)), x - i);
}

vec3 bokehColor(float h) {
    if (uBokehMode < 0.5) return hsv2rgb(vec3(h, 0.55, 1.0));
    if (uBokehMode < 1.5) return mix(vec3(1.0, 0.55, 0.2), vec3(1.0, 0.9, 0.55), h);
    if (uBokehMode < 2.5) return mix(vec3(0.3, 0.6, 1.0), vec3(0.6, 1.0, 0.95), h);
    if (uBokehMode < 3.5) return mix(vec3(1.0, 0.45, 0.75), vec3(0.75, 0.5, 1.0), h);
    return uBokehColor * (0.8 + 0.4 * h);
}

// Smooth 1D value noise, for the uneven top of the snow on the ground.
float vnoise(float x) {
    float i = floor(x);
    float f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    return mix(hash(vec2(i, 3.7)), hash(vec2(i + 1.0, 3.7)), f);
}

vec4 filterMain(vec2 p) {
    float a = 0.0;
    float w = 0.0;
    float blockHit = 0.0;
    // ---- where to sample: glitch distortions, pixelate, then colour fringe ----
    vec2 q = p;
    a = f_g_shake.x;
    if (a > 0.003) {
        float ts = floor(uTime * (3.0 + f_g_shake.y * 20.0));
        q += (vec2(hash(vec2(ts, 1.3)), hash(vec2(ts, 7.9))) - 0.5) * a * 40.0;
    }
    a = f_g_wave.x;
    if (a > 0.003) q.x += sin(p.y * 0.025 + uTime * (1.0 + f_g_wave.y * 8.0)) * a * 28.0;
    a = f_g_vhs.x;
    if (a > 0.003) {
        float sp = 0.5 + f_g_vhs.y * 2.0;
        q.x += sin(p.y * 0.045 + uTime * 3.0 * sp) * a * 5.0;
        float y0 = fract(uTime * 0.12 * sp) * uSize.y * 1.2 - uSize.y * 0.1;
        float band = 1.0 - smoothstep(0.0, uSize.y * 0.05, abs(p.y - y0));
        q.x += (hash(vec2(floor(p.y / 3.0), floor(uTime * 30.0))) - 0.5) * band * a * 50.0;
    }
    a = f_g_shift.x;
    if (a > 0.003) {
        float ts = floor(uTime * (2.0 + f_g_shift.y * 22.0));
        float bh = uSize.y * (0.015 + 0.06 * hash(vec2(ts, 4.2)));
        float band = floor(p.y / bh);
        if (hash(vec2(band, ts)) < a * 0.45) q.x += (hash(vec2(band, ts + 7.0)) - 0.5) * uSize.x * 0.2 * a;
    }
    a = f_g_blocks.x;
    if (a > 0.003) {
        float ts = floor(uTime * (2.0 + f_g_blocks.y * 18.0));
        float bsz = 32.0 + 64.0 * hash(vec2(ts, 2.1));
        vec2 cell = floor(p / bsz);
        if (hash(cell + ts * 1.31) < a * 0.22) {
            q += (vec2(hash(cell + ts + 3.3), hash(cell + ts + 5.7)) - 0.5) * bsz * 3.0;
            blockHit = 1.0;
        }
    }
    if (f_pixel.x > 0.003) {
        float bs = 2.0 + f_pixel.x * 46.0;
        q = (floor(q / bs) + 0.5) * bs;
    }
    vec3 own = SRC(q);
    if (f_chroma.x > 0.003) {
        vec2 off = vec2(f_chroma.x * 14.0, 0.0);
        own = vec3(SRC(q + off).r, own.g, SRC(q - off).b);
    }
    a = f_g_rgb.x;
    if (a > 0.003) {
        float ts = floor(uTime * (3.0 + f_g_rgb.y * 20.0));
        float j = (hash(vec2(ts, 11.0)) - 0.5) * 2.0;
        vec2 off = vec2(a * 6.0 + j * a * 22.0, (hash(vec2(ts, 13.0)) - 0.5) * a * 6.0);
        own = vec3(SRC(q + off).r, own.g, SRC(q - off).b);
    }
    a = f_g_bleed.x;
    if (a > 0.003) {
        vec3 s1 = SRC(q - vec2(4.0 + a * 10.0, 0.0));
        vec3 s2 = SRC(q - vec2(8.0 + a * 22.0, 0.0));
        own = mix(own, max(own, (s1 + s2) * 0.5), a * 0.8);
    }
    // Video decoders can hand back values a little outside 0..1, and pow() of a negative number
    // is undefined on the GPU: on Adreno a lifted white turned flat cyan.
    own = clamp(own, 0.0, 1.0);

    // ---- dynamic light: y (and z) are live corrections measured from the stream (DynLight) ----
    a = f_d_black.x;
    if (a > 0.003) {
        float bp = a * f_d_black.y;
        own = clamp((own - bp) / max(1.0 - bp, 0.05), 0.0, 1.0);
    }
    a = f_d_exp.x;
    if (a > 0.003) {
        // Linear gain with a soft knee, so lifted highlights roll off instead of clipping.
        vec3 t = own * exp2(a * f_d_exp.y);
        vec3 over = max(t - 0.8, 0.0);
        own = min(t, vec3(0.8)) + 0.2 * over / (over + 0.2);
    }
    a = f_d_gamma.x;
    if (a > 0.003) own = pow(max(own, 0.0), vec3(exp2(a * f_d_gamma.y)));
    a = f_d_con.x;
    if (a > 0.003) own = clamp((own - f_d_con.z) * (1.0 + a * f_d_con.y) + f_d_con.z, 0.0, 1.0);

    float L0 = lum3(own);

    // ---- light ----
    a = f_exposure.x;
    if (abs(a) > 0.003) own = clamp(own * pow(2.0, a * 2.0 * bandw(f_exposure, L0)), 0.0, 1.0);
    a = f_bright.x;
    if (abs(a) > 0.003) {
        // Lift or lower with a gentle roll-off near white, so highlights do not clip as fast.
        w = bandw(f_bright, L0);
        vec3 up = 1.0 - pow(1.0 - own, vec3(1.0 + a * 1.5));
        vec3 dn = pow(own, vec3(1.0 - a * 1.5));
        own = mix(own, a > 0.0 ? up : dn, w);
    }
    a = f_contrast.x;
    if (abs(a) > 0.003) own = clamp(mix(own, (own - 0.5) * (1.0 + a * 1.5) + 0.5, bandw(f_contrast, L0)), 0.0, 1.0);
    a = f_highlights.x;
    if (abs(a) > 0.003) {
        float L = lum3(own);
        w = smoothstep(0.45, 1.0, L) * bandw(f_highlights, L0);
        own = clamp(own * (1.0 + a * 0.6 * w), 0.0, 1.0);
    }
    a = f_shadows.x;
    if (abs(a) > 0.003) {
        float L = lum3(own);
        w = (1.0 - smoothstep(0.0, 0.55, L)) * bandw(f_shadows, L0);
        own = clamp(own + a * 0.35 * w * (1.0 - own), 0.0, 1.0);
        if (a < 0.0) own = clamp(own * (1.0 + a * 0.6 * w), 0.0, 1.0);
    }
    a = f_gamma.x;
    if (abs(a) > 0.003) own = mix(own, pow(max(own, 0.0), vec3(pow(2.0, -a * 1.5))), bandw(f_gamma, L0));
    a = f_fade.x;
    if (a > 0.003) {
        w = bandw(f_fade, L0);
        own = mix(own, own * (1.0 - a * 0.35) + a * 0.22, w);
    }
    a = f_whites.x;
    if (abs(a) > 0.003) {
        // Raising moves the white point down, so the top tones reach full white; lowering rolls them off.
        w = smoothstep(0.35, 1.0, lum3(own));
        own = a > 0.0 ? clamp(own / (1.0 - a * 0.3 * w), 0.0, 1.0) : own * (1.0 + a * 0.3 * w * w);
    }
    a = f_blacks.x;
    if (abs(a) > 0.003) {
        w = 1.0 - smoothstep(0.0, 0.45, lum3(own));
        if (a > 0.0) own = own + a * 0.18 * w * (1.0 - own);
        else {
            float bp = -a * 0.12 * w;
            own = clamp((own - bp) / (1.0 - bp), 0.0, 1.0);
        }
    }
    a = f_dehaze.x;
    if (abs(a) > 0.003) {
        // Haze lifts every colour channel, so the darkest channel around a pixel (the "dark
        // channel") tells how much haze is in front of it.
        float dc = min(own.r, min(own.g, own.b));
        for (int k = 0; k < 4; k++) {
            float ang = float(k) * 1.5707963 + 0.4;
            vec3 s = SRC(q + vec2(cos(ang), sin(ang)) * uBlur);
            dc = min(dc, min(s.r, min(s.g, s.b)));
        }
        if (a > 0.0) {
            float t = max(1.0 - a * 0.85 * dc, 0.3);
            own = clamp((own - 0.92 * (1.0 - t)) / t, 0.0, 1.0);
            float L = lum3(own);
            own = clamp(mix(vec3(L), own, 1.0 + a * 0.15), 0.0, 1.0);
        } else {
            own = mix(own, vec3(0.86), -a * 0.5 * (0.5 + 0.5 * (1.0 - dc)));
        }
    }

    // ---- detail ----
    a = f_clarity.x;
    if (abs(a) > 0.003) {
        float L = lum3(own);
        float Lb = L0;
        for (int k = 0; k < 8; k++) {
            float ang = float(k) * 0.7853981;
            vec2 d = vec2(cos(ang), sin(ang));
            Lb += lumAt(q + d * uBlur) + lumAt(q + d * uBlur * 0.5);
        }
        Lb = Lb / 17.0;
        own = clamp(own * (1.0 + a * 2.5 * (L - Lb) * bandw(f_clarity, L0) / max(L, 0.05)), 0.0, 1.0);
    }
    a = f_mtex.x;
    if (abs(a) > 0.003) {
        // Medium-scale detail: the difference from a ring a few pixels out. Raising it adds that
        // detail back; lowering it pulls each pixel towards the ring, which smooths skin.
        float r = max(uSize.y / 1080.0, 0.6) * 3.5;
        float L = lum3(own);
        float Lm = 0.0;
        for (int k = 0; k < 8; k++) {
            float ang = float(k) * 0.7853981 + 0.2;
            Lm += lumAt(q + vec2(cos(ang), sin(ang)) * r);
        }
        Lm = Lm * 0.125;
        float amt = a > 0.0 ? a * 2.2 : a;
        own = clamp(own * (1.0 + amt * (L0 - Lm) * bandw(f_mtex, L0) / max(L, 0.05)), 0.0, 1.0);
    }
    a = f_texture.x;
    if (abs(a) > 0.003) {
        float L = lum3(own);
        float ln = lumAt(q + vec2(1.25, 0.0)) + lumAt(q - vec2(1.25, 0.0))
                 + lumAt(q + vec2(0.0, 1.25)) + lumAt(q - vec2(0.0, 1.25));
        float lap = L0 - ln * 0.25;
        own = clamp(own * (1.0 + a * 3.0 * lap * bandw(f_texture, L0) / max(L, 0.05)), 0.0, 1.0);
    }
    a = f_soft.x;
    if (a > 0.003) {
        vec3 acc = own;
        float r = uBlur * (0.4 + a);
        for (int k = 0; k < 8; k++) {
            float ang = float(k) * 0.7853981 + 0.39;
            vec2 d = vec2(cos(ang), sin(ang));
            acc += SRC(q + d * r) + SRC(q + d * r * 0.5);
        }
        acc = acc / 17.0;
        own = mix(own, max(own, acc) * 0.5 + acc * 0.5, a * bandw(f_soft, L0));
    }

    // ---- colour ----
    a = f_temp.x;
    if (abs(a) > 0.003) {
        w = bandw(f_temp, L0);
        own = clamp(own * mix(vec3(1.0), vec3(1.0 + a * 0.25, 1.0 + a * 0.03, 1.0 - a * 0.25), w), 0.0, 1.0);
    }
    a = f_tint.x;
    if (abs(a) > 0.003) {
        w = bandw(f_tint, L0);
        own = clamp(own * mix(vec3(1.0), vec3(1.0 + a * 0.12, 1.0 - a * 0.2, 1.0 + a * 0.12), w), 0.0, 1.0);
    }
    a = f_hue.x;
    if (abs(a) > 0.003) {
        vec3 h = rgb2hsv(own);
        h.x = fract(h.x + a * 0.5);
        own = mix(own, hsv2rgb(h), bandw(f_hue, L0));
    }
    a = f_sat.x;
    if (abs(a) > 0.003) {
        float L = lum3(own);
        own = clamp(mix(vec3(L), own, 1.0 + a * bandw(f_sat, L0)), 0.0, 1.0);
    }
    a = f_vib.x;
    if (abs(a) > 0.003) {
        float L = lum3(own);
        float cs = sat3(own);
        own = clamp(mix(vec3(L), own, 1.0 + a * (1.0 - cs) * bandw(f_vib, L0)), 0.0, 1.0);
    }

    // ---- colour grading ----
    a = f_calib.x;
    if (a > 0.003) {
        own = mix(own, clamp(vec3(dot(uCal0, own), dot(uCal1, own), dot(uCal2, own)), 0.0, 1.0), a);
        float b = f_calib.y;
        if (abs(b) > 0.003) {
            // Balance: orange to the left, cyan to the right, in the darker tones.
            float sh = 1.0 - smoothstep(0.0, 0.6, lum3(own));
            own = clamp(own * (1.0 + vec3(-b * 0.18, b * 0.03, b * 0.2) * sh * a), 0.0, 1.0);
        }
    }
    a = f_hsl.x;
    if (a > 0.003) {
        vec3 hv = rgb2hsv(own);
        // Greys have no colour to pick, so they stay as they are.
        float sw = smoothstep(0.02, 0.2, hv.y) * a;
        float hh = hv.x * 360.0;
        float dh = hslPick(uHslH0, uHslH1, hh);
        float ds = hslPick(uHslS0, uHslS1, hh);
        float dl = hslPick(uHslL0, uHslL1, hh);
        if (abs(dh) + abs(ds) + abs(dl) > 0.001) {
            hv.x = fract(hv.x + dh * (40.0 / 360.0) * sw);
            hv.y = clamp(hv.y * (1.0 + ds * sw), 0.0, 1.0);
            own = clamp(hsv2rgb(hv) * (1.0 + dl * 0.5 * sw), 0.0, 1.0);
        }
    }
    a = f_split.x;
    if (a > 0.003) {
        float L = lum3(own);
        float piv = 0.5 - f_split.y * 0.35;
        float wh = smoothstep(piv - 0.4, piv + 0.4, L);
        own = mix(own, setLum(hsv2rgb(vec3(uSplit.x, 1.0, 1.0)), L), (1.0 - wh) * uSplit.y * 0.6 * a);
        own = mix(own, setLum(hsv2rgb(vec3(uSplit.z, 1.0, 1.0)), lum3(own)), wh * uSplit.w * 0.6 * a);
    }
    a = f_curves.x;
    if (a > 0.003) own = mix(own, vec3(curveAt(own.r).r, curveAt(own.g).g, curveAt(own.b).b), a);
    a = f_lut.x;
    if (a > 0.003 && uLutN > 1.5) own = mix(own, lut3(own), a);

    // ---- style ----
    a = f_mono.x;
    if (a > 0.003) own = mix(own, MONO(lum3(own)), a * bandw(f_mono, L0));
    a = f_gmap.x;
    if (a > 0.003) own = mix(own, GRAD(lum3(own)), a * bandw(f_gmap, L0));
    a = f_poster.x;
    if (a > 0.003) {
        float lv = floor(mix(24.0, 2.0, a));
        own = mix(own, floor(own * lv + 0.5) / lv, bandw(f_poster, L0));
    }
    a = f_invert.x;
    if (a > 0.003) own = mix(own, 1.0 - own, a * bandw(f_invert, L0));

    // ---- effects ----
    a = f_ovl.x;
    if (a > 0.003) {
        vec4 s = OVL(p);
        float op = a * s.a * bandw(f_ovl, L0);
        if (uBlend < 0.5 || uBlend > 1.5) {
            own = mix(own, clamp(blendMode(own, s.rgb, uBlend), 0.0, 1.0), op);
        } else {
            own = hash(floor(p) + uSeed) < op ? s.rgb : own;      // Dissolve
        }
    }
    a = f_grain.x;
    if (a > 0.003) {
        vec2 g = floor(p / uGrainSize) + uSeed;
        float n = hash(g) - 0.5;
        vec3 nc = uGrainColor > 0.5 ? vec3(hash(g + 17.0), hash(g + 31.0), hash(g + 47.0)) - 0.5 : vec3(n);
        // Film grain shows most in the midtones.
        float mid = 1.0 - abs(lum3(own) * 2.0 - 1.0) * 0.6;
        own = clamp(own + nc * a * 0.35 * mid * bandw(f_grain, L0), 0.0, 1.0);
    }
    a = f_bokeh.x;
    if (a > 0.003) {
        vec3 acc = vec3(0.0);
        float sp = 0.2 + f_bokeh.y * 1.6;
        for (int k = 0; k < 4; k++) {
            float fl = float(k);
            float S = uSize.y * (0.07 + f_bokeh.z * 0.2) * (1.0 + fl * 0.45);
            vec2 drift = vec2(sin(uTime * 0.07 * sp + fl * 2.1) * S * 0.8, -uTime * S * 0.06 * sp * (1.0 + fl * 0.35));
            vec2 pp = p - drift + vec2(fl * 37.0, fl * 91.0);
            vec2 c = floor(pp / S);
            float r = hash(c + fl * 17.0);
            if (r < uBokehDensity) {
                vec2 ctr = (c + 0.5 + (vec2(hash(c + 3.1 + fl), hash(c + 7.7 + fl)) - 0.5) * 0.3) * S;
                float rad = S * (0.15 + 0.2 * hash(c + 11.3 + fl));
                float d = length(pp - ctr) / rad;
                float disc = (1.0 - smoothstep(0.8, 1.0, d)) * (0.55 + 0.45 * smoothstep(0.5, 0.95, d));
                float tw = 0.65 + 0.35 * sin(uTime * (0.6 + r * 1.7) * sp + r * 6.28);
                acc += bokehColor(hash(c + 23.0 + fl)) * disc * tw * (0.55 - fl * 0.08);
            }
        }
        own = 1.0 - (1.0 - own) * (1.0 - clamp(acc * a, 0.0, 1.0));
    }
    a = f_glow.x;
    if (a > 0.003) {
        // The bright parts around the pixel, spread out and added back like light.
        vec3 acc = max(own - 0.6, 0.0);
        float r = uBlur * (1.0 + f_glow.y * 4.0);
        for (int k = 0; k < 12; k++) {
            float ang = float(k) * 0.5235988 + 0.26;
            vec2 d = vec2(cos(ang), sin(ang));
            acc += max(SRC(q + d * r) - 0.6, 0.0) + max(SRC(q + d * r * 0.45) - 0.6, 0.0);
        }
        acc = acc / 25.0 * 2.5;
        own = 1.0 - (1.0 - own) * (1.0 - clamp(acc * a * 1.5, 0.0, 1.0));
    }
    // ---- glitch colour effects ----
    if (blockHit > 0.5) own = mix(own, own.gbr * vec3(1.25, 0.85, 1.3), 0.6);
    a = f_g_vhs.x;
    if (a > 0.003) {
        float sp = 0.5 + f_g_vhs.y * 2.0;
        float y0 = fract(uTime * 0.12 * sp) * uSize.y * 1.2 - uSize.y * 0.1;
        float band = 1.0 - smoothstep(0.0, uSize.y * 0.05, abs(p.y - y0));
        own = mix(own, vec3(hash(floor(p / 2.0) + fract(uTime * 9.1) * 50.0)), band * a * 0.5);
        own *= 1.0 - a * 0.08;
    }
    a = f_g_swap.x;
    if (a > 0.003) {
        float ts = floor(uTime * (2.0 + f_g_swap.y * 14.0));
        float r = hash(vec2(ts, 21.0));
        if (r < a * 0.35) own = r < a * 0.17 ? own.brg : own.gbr;
    }
    a = f_g_flicker.x;
    if (a > 0.003) {
        float ts = floor(uTime * (6.0 + f_g_flicker.y * 30.0));
        own *= 1.0 - a * 0.55 * hash(vec2(ts, 31.0));
    }
    a = f_g_scan.x;
    if (a > 0.003) {
        float yy = p.y + uTime * (30.0 + f_g_scan.y * 240.0);
        float line = 0.5 + 0.5 * sin(yy * 0.7);
        float roll = 1.0 - smoothstep(0.0, uSize.y * 0.08, abs(fract(uTime * (0.08 + f_g_scan.y * 0.3)) * uSize.y - p.y));
        own *= 1.0 - a * (0.25 * line + 0.25 * roll);
    }
    a = f_g_static.x;
    if (a > 0.003) {
        float ts = floor(uTime * (4.0 + f_g_static.y * 20.0));
        float burst = 0.25 + 0.75 * step(0.65, hash(vec2(ts, 41.0)));
        float n = hash(floor(p / 2.0) + fract(uTime * 7.31) * 100.0);
        own = mix(own, vec3(n), a * burst * 0.65);
    }
    a = f_vignette.x;
    if (abs(a) > 0.003) {
        vec2 c = (p / uSize - 0.5) * vec2(uSize.x / uSize.y, 1.0);
        float r = length(c) / length(vec2(uSize.x / uSize.y, 1.0) * 0.5);
        float v = smoothstep(uVigSize, uVigSize + 0.55, r);
        own = a > 0.0 ? own * (1.0 - a * v) : mix(own, vec3(1.0), -a * v * 0.85);
    }
    a = f_snow.x;
    if (a > 0.003) {
        // Three layers of flakes: near ones bigger, brighter and faster, far ones small and slow.
        float u = uSize.y / 1080.0;
        float sp = 0.25 + f_snow.y * 1.5;
        float sz = 0.4 + f_snow.z * 1.6;
        float flake = 0.0;
        for (int k = 0; k < 3; k++) {
            float fl = float(k);
            float depth = 1.0 - fl * 0.32;
            float S = u * (86.0 - fl * 22.0);
            vec2 drift = vec2(uTime * uSnow.y * u * 70.0 * depth, uTime * u * 55.0 * sp * (0.4 + 0.6 * depth));
            vec2 pp = p - drift + vec2(fl * 53.0, fl * 29.0);
            vec2 c = floor(pp / S);
            float r = hash(c + fl * 19.3);
            if (r < uSnow.x) {
                vec2 ctr = (c + 0.25 + 0.5 * vec2(hash(c + 1.7 + fl), hash(c + 5.3 + fl))) * S;
                ctr.x += sin(uTime * (0.5 + r * 1.2) * sp + r * 40.0) * S * 0.12;
                float rad = u * sz * mix(2.6, 5.5, (depth - 0.36) / 0.64) * (0.6 + 0.8 * hash(c + 9.1 + fl));
                float d = length(pp - ctr);
                float core = 1.0 - smoothstep(rad * 0.35, rad, d);
                float halo = 1.0 - smoothstep(rad, rad * 2.8, d);
                float tw = 0.8 + 0.2 * sin(uTime * (1.5 + r * 3.0) + r * 60.0);
                flake += (core * 0.85 + halo * 0.22) * tw * (0.45 + 0.55 * depth);
            }
        }
        own = mix(own, vec3(0.96, 0.98, 1.0), clamp(flake * a, 0.0, 1.0));
        if (uSnow.z > 0.5) {
            // A thin layer of snow along the bottom: bumpy on top, a bright rim, the odd glint.
            float x = p.x / u;
            float top = uSize.y - u * (7.0 + 7.0 * vnoise(x / 70.0) + 3.0 * vnoise(x / 17.0 + 7.0) + 1.2 * vnoise(x / 5.0 + 3.0));
            float edge = smoothstep(top - u * 1.0, top + u * 1.2, p.y);
            if (edge > 0.0) {
                float inside = clamp((p.y - top) / (u * 12.0), 0.0, 1.0);
                float rim = 1.0 - smoothstep(u * 0.5, u * 3.0, p.y - top);
                vec3 sn = mix(vec3(0.9, 0.93, 0.985), vec3(1.0), rim) * (1.0 - 0.12 * inside);
                sn *= 0.95 + 0.05 * hash(floor(p / max(u, 1.0)));
                float G = u * 4.0;
                vec2 gc = floor(p / G);
                float hg = hash(gc + 71.0);
                if (hg > 0.9 && inside < 0.75) {
                    float gd = length(p - (gc + 0.5) * G) / u;
                    float pulse = pow(max(sin(uTime * (1.0 + hg * 2.5) + hg * 90.0), 0.0), 8.0);
                    sn = min(sn + vec3(pulse * (clamp(1.4 - gd, 0.0, 1.0) + 0.35 * clamp(1.0 - gd / 3.5, 0.0, 1.0))), vec3(1.0));
                }
                own = mix(own, sn, edge * min(1.0, a * 1.5));
            }
        }
    }
    return vec4(own, 1.0);
}
"""

    private val COMMON_UNIFORMS = listOf("uSize", "uBlur", "uBlend", "uSeed", "uGrainSize",
        "uGrainColor", "uVigSize", "uTime", "uBokehMode", "uBokehColor", "uBokehDensity", "uSnow",
        "uHslH0", "uHslH1", "uHslS0", "uHslS1", "uHslL0", "uHslL1", "uCal0", "uCal1", "uCal2", "uSplit", "uLutN")

    private const val EXTRA_UNIFORMS =
        "uniform float uTime;\nuniform float uBokehMode;\nuniform vec3 uBokehColor;\nuniform float uBokehDensity;\nuniform vec4 uSnow;\n" +
        "uniform vec4 uHslH0;\nuniform vec4 uHslH1;\nuniform vec4 uHslS0;\nuniform vec4 uHslS1;\n" +
        "uniform vec4 uHslL0;\nuniform vec4 uHslL1;\nuniform vec3 uCal0;\nuniform vec3 uCal1;\nuniform vec3 uCal2;\n" +
        "uniform vec4 uSplit;\nuniform float uLutN;\n"

    /** AGSL for RuntimeShader with every filter available. Children: content (video), ovl, grad, mono, curve, lut. */
    val AGSL: String by lazy { agsl(null) }

    /**
     * AGSL with only the filters in [active] left adjustable. Every other filter's uniform becomes
     * a zero constant, so the compiler drops its code entirely. One big shader with every filter
     * behind a branch made the GPU about 6 ms slower per frame, enough to stutter the video.
     */
    fun agsl(active: Set<String>?): String =
        buildString {
            append("uniform shader content;\nuniform shader ovl;\nuniform shader grad;\nuniform shader mono;\n")
            append("uniform shader curve;\nuniform shader lut;\n")
            append("uniform vec2 uSize;\nuniform float uBlur;\nuniform float uBlend;\nuniform float uSeed;\n")
            append("uniform float uGrainSize;\nuniform float uGrainColor;\nuniform float uVigSize;\n")
            append(EXTRA_UNIFORMS)
            for (f in FilterDefs.FILTERS) {
                if (active == null || f.key in active) append("uniform vec3 f_").append(f.key).append(";\n")
                else append("const vec3 f_").append(f.key).append(" = vec3(0.0);\n")
            }
            append("vec3 SRC(vec2 p) { return content.eval(p).rgb; }\n")
            append("vec4 OVL(vec2 p) { return ovl.eval(p); }\n")
            append("vec3 GRAD(float t) { return grad.eval(vec2(clamp(t, 0.0, 1.0) * 255.0 + 0.5, 0.5)).rgb; }\n")
            append("vec3 MONO(float t) { return mono.eval(vec2(clamp(t, 0.0, 1.0) * 255.0 + 0.5, 0.5)).rgb; }\n")
            append("vec3 CURVE(float i) { return curve.eval(vec2(i + 0.5, 0.5)).rgb; }\n")
            append("vec3 LUTAT(vec2 p) { return lut.eval(p).rgb; }\n")
            append(BODY)
            append("half4 main(vec2 p) { half4 src = content.eval(p); vec4 o = filterMain(p); return half4(half3(o.rgb), src.a); }\n")
        }

    /**
     * GLSL ES 3.0 fragment shader for our own GL pass. The video comes in as an external OES
     * texture with its SurfaceTexture transform; overlay, gradient and monotone ramps are plain 2D
     * textures. vUv is 0..1 over the output, uSize the output size in pixels.
     */
    val GLSL: String by lazy { glsl(null) }

    /** GLSL with only the filters in [active] adjustable, like [agsl]. */
    fun glsl(active: Set<String>?): String =
        buildString {
            append("#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\nprecision highp float;\n")
            append("in vec2 vUv;\nout vec4 fragColor;\n")
            append("uniform samplerExternalOES uVideo;\nuniform mat4 uTexMatrix;\n")
            append("uniform sampler2D uOvl;\nuniform vec2 uOvlScale;\nuniform vec2 uOvlOff;\nuniform sampler2D uGrad;\nuniform sampler2D uMono;\n")
            append("uniform sampler2D uCurve;\nuniform sampler2D uLut;\n")
            append("uniform vec2 uSize;\nuniform float uBlur;\nuniform float uBlend;\nuniform float uSeed;\n")
            append("uniform float uGrainSize;\nuniform float uGrainColor;\nuniform float uVigSize;\n")
            append(EXTRA_UNIFORMS)
            for (f in FilterDefs.FILTERS) {
                if (active == null || f.key in active) append("uniform vec3 f_").append(f.key).append(";\n")
                else append("const vec3 f_").append(f.key).append(" = vec3(0.0);\n")
            }
            append("vec3 SRC(vec2 p) { vec2 uv = clamp(p / uSize, 0.0, 1.0); uv.y = 1.0 - uv.y; ")
            append("return texture(uVideo, (uTexMatrix * vec4(uv, 0.0, 1.0)).xy).rgb; }\n")
            append("vec4 OVL(vec2 p) { return texture(uOvl, p * uOvlScale + uOvlOff); }\n")
            append("vec3 GRAD(float t) { return texture(uGrad, vec2(clamp(t, 0.0, 1.0), 0.5)).rgb; }\n")
            append("vec3 MONO(float t) { return texture(uMono, vec2(clamp(t, 0.0, 1.0), 0.5)).rgb; }\n")
            append("vec3 CURVE(float i) { return texture(uCurve, vec2((i + 0.5) / 256.0, 0.5)).rgb; }\n")
            append("vec3 LUTAT(vec2 p) { return texture(uLut, p / vec2(uLutN * uLutN, uLutN)).rgb; }\n")
            append(BODY)
            append("void main() { vec2 p = vec2(vUv.x, 1.0 - vUv.y) * uSize; fragColor = filterMain(p); }\n")
        }

    val ALL_UNIFORMS: List<String> get() = COMMON_UNIFORMS + FILTER_UNIFORMS
}
