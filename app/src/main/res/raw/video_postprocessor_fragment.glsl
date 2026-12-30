#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require

precision highp float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform highp mat4 uVideoMatrix;
uniform samplerExternalOES uVideoTex;
uniform sampler2D uCompensateTex;
uniform highp vec2 uOutputSize;
uniform highp vec2 uSurfaceSize;
uniform highp vec2 uViewportSize;
uniform highp vec2 uViewportOffset;
uniform highp float uInverseViewportWidth;

const vec3 horOffsets = vec3(0.0, -0.884, 1.069003);
const vec3 slopes = vec3(0.0);

vec3 curve(vec3 x) {
    return (x + slopes * x) / (1.0 + slopes * x);
}

vec3 videoColor(vec2 texCoord) {
    return texture(uVideoTex, texCoord).rgb;
}

vec2 videoCoord(vec2 displayCoord) {
    return (uVideoMatrix * vec4(displayCoord, 0.0, 1.0)).xy;
}

vec3 converge(vec2 displayCoord) {
    vec3 positions = horOffsets * uInverseViewportWidth + displayCoord.x;

    return vec3(
        videoColor(videoCoord(vec2(positions.r, displayCoord.y))).r,
        videoColor(videoCoord(vec2(positions.g, displayCoord.y))).g,
        videoColor(videoCoord(vec2(positions.b, displayCoord.y))).b
    );
}

vec3 correct(vec3 color) {
    vec2 viewportCoord = gl_FragCoord.xy / uSurfaceSize;
    vec2 outputCoord = (uViewportOffset + viewportCoord * uViewportSize) / uOutputSize;
    outputCoord.y = 1.0 - outputCoord.y;
    vec3 corrections = curve(texture(uCompensateTex, outputCoord).rgb);
    float minValue = min(corrections.r, min(corrections.g, corrections.b));
    return color * minValue / max(corrections, vec3(0.00001));
}

void main() {
    fragColor = vec4(correct(converge(vTexCoord)), 1.0);
}
