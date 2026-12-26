#version 150
uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
in vec3 Position;
in vec4 Color;
in vec2 UV0;
out vec2 texCoord;
out vec4 surface;

void main() {
    surface = Color;
    texCoord = UV0;
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
}
