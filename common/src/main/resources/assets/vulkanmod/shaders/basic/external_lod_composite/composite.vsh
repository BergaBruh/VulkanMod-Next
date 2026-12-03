#version 450

const vec4 pos[] = { vec4(-1.0, -1.0, 1.0, 1.0), vec4(3.0, -1.0, 1.0, 1.0), vec4(-1.0, 3.0, 1.0, 1.0) };
const vec2 uv[] = { vec2(0.0, 1.0), vec2(2.0, 1.0), vec2(0.0, -1.0) };

layout(location = 0) out vec2 outUV;

void main() {
    outUV = uv[gl_VertexIndex];
    gl_Position = pos[gl_VertexIndex];
}
