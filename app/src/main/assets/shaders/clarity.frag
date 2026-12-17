// The SDR effect receives linear BT.709. Work on perceptual brightness, then
// apply a bounded RGB gain. Keep the original chromaticity and opacity.
precision highp float;
uniform sampler2D uVideo;
uniform vec2 uPixel;
uniform float uStrength;
varying highp vec2 uv;

float luminance(vec3 linear) {
    return sqrt(max(0.0, dot(linear, vec3(.2126, .7152, .0722))));
}
float readY(vec2 offset) {
    vec2 at = clamp(uv + offset, .5 * uPixel, 1.0 - .5 * uPixel);
    return luminance(texture2D(uVideo, at).rgb);
}

void main() {
    vec4 src = texture2D(uVideo, uv);
    vec2 dx = vec2(uPixel.x, 0.0);
    vec2 dy = vec2(0.0, uPixel.y);
    float c = luminance(src.rgb);
    float n = readY(-dy), s = readY(dy), w = readY(-dx), e = readY(dx);
    float lo = min(c, min(min(n,s), min(w,e)));
    float hi = max(c, max(max(n,s), max(w,e)));
    float span = hi - lo;
    float fine = c - .25 * (n + s + w + e);
    float medium = c - .25 * (readY(dx * 2.0) + readY(-dx * 2.0) +
                             readY(dy * 2.0) + readY(-dy * 2.0));
    float support = smoothstep(.008, .046, max(abs(n-s), abs(w-e)));
    float gate = smoothstep(.012, .065, span) * (1.0 - smoothstep(.42, .88, span));
    float room = smoothstep(.025, .13, c) * (1.0 - smoothstep(.80, .97, c));
    float gain = uStrength * gate * support * room / (1.0 + 1.55 * span);
    float limit = min(.055, span * .22);
    float delta = clamp((fine + .36 * medium) * gain, max(-limit, lo - c), min(limit, hi - c));
    float ratio = clamp(1.0 + delta / max(.025, c), .84, 1.14);
    float peak = max(src.r, max(src.g, src.b));
    float linearGain = min(ratio * ratio, 1.0 / max(.0001, peak));
    gl_FragColor = vec4(src.rgb * linearGain, src.a);
}
