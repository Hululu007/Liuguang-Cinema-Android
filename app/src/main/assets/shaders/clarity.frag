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
    // Use the same nine samples for both scales. A coherent contour has
    // similar signed gradients at one and two texels. Spurious single-pixel
    // changes and ringing usually disagree or reverse direction.
    float nn = readY(-2.0*dy), ss = readY(2.0*dy);
    float ww = readY(-2.0*dx), ee = readY(2.0*dx);
    vec2 nearEdge = vec2(e-w, s-n);
    vec2 farEdge = vec2(ee-ww, ss-nn);
    float energy = dot(nearEdge,nearEdge);
    float align = max(dot(nearEdge,farEdge),0.0) *
        inversesqrt((energy + .00018)*(dot(farEdge,farEdge) + .0004));
    float guide = smoothstep(.16,.91,align);
    // Estimate curvature across an edge instead of sharpening texture
    // running along it. Fall back to equal weights near the noise floor.
    vec2 weights = (nearEdge * nearEdge + .0001) / (energy + .0002);
    float fine = c - .5 * dot(weights,vec2(w+e,n+s));
    float medium = c - .5 * dot(weights,vec2(ww+ee,nn+ss));
    float agreement = smoothstep(.0,.00024,fine*medium);
    float band = fine + .68 * medium * agreement;
    float support = smoothstep(.0001,.0025,energy) * (.12 + .88 * guide);
    float gate = smoothstep(.014,.060,span) * (1.0 - smoothstep(.43,.80,span));
    float room = smoothstep(.035,.12,c) * (1.0 - smoothstep(.84,.975,c));
    float value = band * uStrength * gate * support * room / (1.0 + .90 * span);
    // A soft knee, then a hard local bound. Flat fields stay unchanged and
    // high-contrast titles don't acquire bright or dark outlines.
    float limit = max(.0001,min(.078,span * .30));
    float delta = value * limit * inversesqrt(limit*limit + value*value);
    delta = clamp(delta,lo-c,hi-c);
    float ratio = clamp(1.0 + delta / max(.025, c), .81, 1.17);
    float peak = max(src.r, max(src.g, src.b));
    float linearGain = min(ratio * ratio, 1.0 / max(.0001, peak));
    gl_FragColor = vec4(src.rgb * linearGain, src.a);
}
