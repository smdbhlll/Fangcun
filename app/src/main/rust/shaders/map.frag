#version 450
precision highp float;
layout(set=0, binding=0) uniform sampler2DArray tiles;
layout(location=0) in vec2 coord;
layout(location=1) flat in vec4 style;
layout(location=2) flat in vec4 color;
layout(location=3) flat in int textureLayer;
layout(location=0) out vec4 result;

void main() {
    if (textureLayer >= 0) {
        vec3 rgb = textureLod(tiles, vec3(coord, float(textureLayer)), 0.0).rgb;
        int mode = int(style.x);
        if ((mode & 1) != 0) {
            rgb = 0.48 * rgb - dot(rgb, vec3(0.24, 0.45, 0.28)) + vec3(149,167,173) / 255.0;
            if ((mode & 2) != 0) rgb = 0.80 * rgb + vec3(4,7,8) / 255.0;
        } else if ((mode & 2) != 0) {
            rgb = 0.74 * rgb + vec3(64,66,64) / 255.0;
        }
        result = vec4(rgb, 1);
        return;
    }
    // Distance to a capsule, or a circle when both endpoints coincide.
    float x = clamp(coord.x, 0.0, style.x);
    if (style.w > 0.0) {
        float period = 12.0 * style.w;
        float halfDash = 2.5 * style.w;
        float offset = mod(x + style.z - halfDash + period * 0.5, period) - period * 0.5;
        x += clamp(offset, -halfDash, halfDash) - offset;
        if (x < 0.0 || x > style.x) discard;
    }
    float coverage = clamp(style.y + 0.5 - length(vec2(coord.x - x, coord.y)), 0.0, 1.0);
    result = vec4(color.rgb, color.a * coverage);
}
