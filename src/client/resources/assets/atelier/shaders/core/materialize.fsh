#version 330
#extension GL_ARB_separate_shader_objects : require

#include <atelier:preview_output.glsl>

uniform sampler2D Sampler0;

layout(location = 0) in vec2 texCoord;
layout(location = 1) in vec4 surface;

float hash(vec2 p) {
    vec3 a = fract(p.xyx * vec3(.1031, .1137, .0973));
    a += dot(a, a.yzx + 23.31);
    return fract((a.x + a.y) * a.z);
}

float ripple(vec2 p, float frequency) {
    vec2 a = floor(p * frequency);
    vec2 w = smoothstep(vec2(0), vec2(1), fract(p * frequency));
    float n = frequency * 8.0;
    return mix(mix(hash(mod(a, n)), hash(mod(a+vec2(1,0), n)), w.x),
               mix(hash(mod(a+vec2(0,1), n)), hash(mod(a+vec2(1,1), n)), w.x), w.y) - .5;
}

void main() {
    float d = (surface.x - .5) * 4.5;
    if (abs(d) > .49) discard;
    vec4 texel = texture(Sampler0, texCoord);
    if (texel.a < .1) discard;

    vec2 p = surface.yz * 12.0;
    float edge = d + .18*ripple(p, 3.0) + .065*ripple(p, 11.0);
    float aa = clamp(fwidth(edge), .004, .055);
    float core = 1.0 - smoothstep(.038, .092+aa, abs(edge));
    float halo = 1.0 - smoothstep(.045, .29, abs(edge));
    // Short swept filaments separate from the trailing edge, never leaving the material.
    float wisps = smoothstep(.18, .41, ripple(vec2(p.x+p.y*.5 + d*.72, p.y*.25), 24.0))
                * smoothstep(-.39,-.19,edge) * (1.0-smoothstep(-.13,-.02,edge));
    float rim = 1.0 - smoothstep(.008, .055+aa, abs(edge-.123));
    float white = max(core, .84*wisps);
    float alpha = max(white*.96, halo*.38 + .29*rim);
    vec3 color = mix(vec3(.76,.91,1.0), vec3(.22,.67,1.0), rim);
    color = mix(color, vec3(1.0,.991,.935), white);
    writePreviewColor(vec4(color, alpha * surface.w * texel.a));
}
