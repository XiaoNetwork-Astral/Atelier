#version 150
in vec4 surface;
out vec4 fragColor;

float grain(vec2 cell) {
    vec3 p = fract(cell.xyx * vec3(0.1031, 0.1137, 0.0973));
    p += dot(p, p.yzx + 23.31);
    return fract((p.x + p.y) * p.z);
}

void main() {
    // A coarse broken front with finer flecks, anchored in block space.
    vec2 uv = surface.yz;
    float noise = grain(floor(uv * 8.0)) * 0.26 + grain(floor(uv * 24.0)) * 0.14;
    float edge = 0.62 * surface.x + noise + 0.08 - surface.w * 1.27;
    if (edge < -0.12) discard;
    float glow = 1.0 - smoothstep(0.0, 0.16, abs(edge));
    float mist = smoothstep(-0.12, 0.035, edge);
    vec3 light = mix(vec3(0.56, 0.84, 0.95), vec3(1.0, 0.99, 0.92), glow);
    fragColor = vec4(light, 0.32 * mist + 0.62 * glow);
}
