#version 330
#extension GL_ARB_separate_shader_objects : require

#include <atelier:preview_output.glsl>
#include <minecraft:dynamictransforms.glsl>

// The lines vertex shader sends color after its two fog distances. Outlines remain visible in fog.
layout(location = 2) in vec4 vertexColor;

void main() {
    if (vertexColor.a == 0.0) discard;
    writePreviewColor(vertexColor * ColorModulator);
}
