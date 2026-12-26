#version 150

uniform vec4 ColorModulator;

uniform sampler2D Sampler0;

in vec4 vertexColor;
in vec4 lightMapColor;
in vec2 texCoord0;

out vec4 fragColor;

void main() {
    vec4 texel = texture(Sampler0, texCoord0);
    if (texel.a < 0.1) discard;
    fragColor = texel * vertexColor * lightMapColor * ColorModulator;
}
