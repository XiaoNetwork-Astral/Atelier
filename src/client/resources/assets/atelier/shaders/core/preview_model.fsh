#version 330
#extension GL_ARB_separate_shader_objects : require

#include <atelier:preview_output.glsl>
#include <minecraft:dynamictransforms.glsl>

uniform sampler2D Sampler0;

layout(location = 2) in vec4 vertexColor;
#ifndef OIT_ALPHA_ONLY
layout(location = 4) in vec4 lightMapColor;
#endif
layout(location = 6) in vec2 texCoord0;

void main() {
    vec4 texel = texture(Sampler0, texCoord0);
    if (texel.a < 0.1) discard;
    vec4 color = texel * vertexColor * ColorModulator;
#ifndef OIT_ALPHA_ONLY
    color *= lightMapColor;
#endif
    writePreviewColor(color);
}
