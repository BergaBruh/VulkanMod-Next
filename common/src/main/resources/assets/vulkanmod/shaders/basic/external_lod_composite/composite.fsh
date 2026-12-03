#version 450

layout(binding = 0) uniform sampler2D ExternalLodColor;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

void main() {
    vec4 color = texture(ExternalLodColor, texCoord);
    if (color.a <= 0.0001) {
        discard;
    }
    fragColor = color;
}
