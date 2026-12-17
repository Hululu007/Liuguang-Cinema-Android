precision highp float;
varying highp vec2 uv;
uniform sampler2D uVideo;
uniform int uTransfer;
const vec3 LUMA_2020 = vec3(.2627, .6780, .0593);
const vec3 LUMA_709 = vec3(.2126, .7152, .0722);

// ST 2084 inverse transfer function. Return absolute luminance in cd/m².
vec3 pqToNits(vec3 code) {
    vec3 p = pow(code, vec3(32.0 / 2523.0));
    vec3 ratio = max(p - 3424.0 / 4096.0, 0.0) / max(2413.0 / 128.0 - 2392.0 / 128.0 * p, .00001);
    return 10000.0 * pow(ratio, vec3(16384.0 / 2610.0));
}

// BT.2100 HLG inverse OETF and OOTF for a nominal 1000 nit reference monitor.
vec3 hlgToNits(vec3 code) {
    vec3 scene = mix(code * code / 3.0,
        (exp((code - .55991073) / .17883277) + .28466892) / 12.0, step(.5, code));
    return 1000.0 * scene * pow(max(dot(scene, LUMA_2020), .000001), .2);
}

void main() {
    vec4 texel = texture2D(uVideo, uv);
    // MediaFormat.COLOR_TRANSFER_ST2084 and COLOR_TRANSFER_HLG.
    if (uTransfer != 6 && uTransfer != 7) {
        gl_FragColor = texel;
        return;
    }
    vec3 code = clamp(texel.rgb, 0.0, 1.0);
    // Avoid amplifying a one-code neutral chroma error in quantized OES samples.
    float spread = max(max(code.r, code.g), code.b) - min(min(code.r, code.g), code.b);
    code = mix(vec3(dot(code, LUMA_2020)), code, smoothstep(.005, .016, spread));
    vec3 linear = (uTransfer == 6 ? pqToNits(code) : hlgToNits(code)) / 203.0;
    vec3 rgb = vec3(dot(linear, vec3(1.660491, -.587641, -.072850)),
                    dot(linear, vec3(-.124550, 1.132900, -.008350)),
                    dot(linear, vec3(-.018151, -.100579, 1.118730)));
    // Preserve mid-tones, compress highlights in luminance instead of clipping RGB.
    float y = max(dot(rgb, LUMA_709), .000001);
    float shoulder = max(y - .65, 0.0);
    float mapped = min(y, .65) + .35 * shoulder / (shoulder + .35);
    vec3 chroma = rgb * (mapped / y) - mapped;
    float high = max(max(chroma.r, chroma.g), chroma.b);
    float low = min(min(chroma.r, chroma.g), chroma.b);
    // Scale chroma toward the neutral axis just enough to keep this hue in gamut.
    float gamut = min((1.0 - mapped) / max(high, .000001), mapped / max(-low, .000001));
    vec3 outRgb = clamp(mapped + chroma * min(gamut, 1.0), 0.0, 1.0);
    // Inverse BT.1886 display EOTF. Applying a camera OETF here crushes
    // shadows and shifts the neutral midtones of display-referred material.
    gl_FragColor = vec4(pow(outRgb, vec3(1.0 / 2.4)), texel.a);
}
