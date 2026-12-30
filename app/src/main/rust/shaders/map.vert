#version 450

// One strip per instance. A nonnegative layer is a tile, -1 a round stroke.
layout(location=0) in vec4 bounds;
layout(location=1) in vec4 params;
layout(location=2) in uint argb;
layout(location=3) in int layer;
layout(push_constant) uniform Camera {
    vec2 pixelScale;
    vec2 origin;
    vec2 axis;
} camera;
layout(location=0) out vec2 coord;
layout(location=1) flat out vec4 style;
layout(location=2) flat out vec4 color;
layout(location=3) flat out int textureLayer;

void main() {
    vec2 corner = vec2(gl_VertexIndex & 1, gl_VertexIndex >> 1);
    vec2 position;
    textureLayer = layer;
    color = unpackUnorm4x8(argb).bgra;
    if (layer >= 0) {
        position = mix(bounds.xy, bounds.zw, corner);
        coord = mix(params.xy, params.zw, corner);
        style = vec4(float(argb), 0, 0, 0);
    } else {
        vec2 delta = bounds.zw - bounds.xy;
        float len = length(delta);
        vec2 axis = len > 0.0 ? delta / len : vec2(1, 0);
        float pad = params.x + 0.75;
        coord = mix(vec2(-pad), vec2(len + pad, pad), corner);
        position = bounds.xy + mat2(axis, vec2(-axis.y, axis.x)) * coord;
        style = vec4(len, params.xyz);
    }
    vec2 axis = camera.axis;
    vec2 pixel = camera.origin + mat2(axis.x, -axis.y, axis.y, axis.x) * (position - camera.origin);
    gl_Position = vec4(pixel * camera.pixelScale - 1.0, 0, 1);
}
