attribute vec4 aPosition;
varying highp vec2 uv;
void main() {
    gl_Position = aPosition;
    uv = .5 * aPosition.xy + .5;
}
