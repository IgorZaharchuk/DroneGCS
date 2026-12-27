#version 450

layout(location = 0) in vec2 inUv;
layout(location = 0) out vec4 outColor;

layout(set = 0, binding = 0, std430) readonly buffer SourceBytes {
    uint words[];
} sourceData;

layout(push_constant) uniform DisplayParams {
    int width;
    int height;
    int yStride;
    int yPixelStride;
    int uStride;
    int uPixelStride;
    int vStride;
    int vPixelStride;
    int yOffset;
    int uOffset;
    int vOffset;
    int packedStride;
    int packedOffset;
    int packedYuyv;
    int colorStandard; // 0 = BT.601, 1 = BT.709
    int fullRange;     // 0 = limited range, 1 = full range
    int rotationDegrees; // clockwise rotation needed to display upright
} p;

float byteAt(int index) {
    uint word = sourceData.words[uint(index) >> 2u];
    return float((word >> (uint(index & 3) * 8u)) & 255u);
}

void main() {
    vec2 sourceUv = inUv;
    if (p.rotationDegrees == 90) sourceUv = vec2(inUv.y, 1.0 - inUv.x);
    else if (p.rotationDegrees == 180) sourceUv = vec2(1.0 - inUv.x, 1.0 - inUv.y);
    else if (p.rotationDegrees == 270) sourceUv = vec2(1.0 - inUv.y, inUv.x);
    ivec2 pixel = ivec2(
        clamp(int(sourceUv.x * float(p.width)), 0, p.width - 1),
        clamp(int(sourceUv.y * float(p.height)), 0, p.height - 1)
    );

    float y;
    float u;
    float v;
    if (p.packedYuyv != 0) {
        int pairOffset = p.packedOffset + pixel.y * p.packedStride + (pixel.x & ~1) * 2;
        int pixelOffset = pairOffset + (pixel.x & 1) * 2;
        y = byteAt(pixelOffset);
        u = byteAt(pairOffset + 1);
        v = byteAt(pairOffset + 3);
    } else {
        y = byteAt(p.yOffset + pixel.y * p.yStride + pixel.x * p.yPixelStride);
        ivec2 chroma = pixel / 2;
        u = byteAt(p.uOffset + chroma.y * p.uStride + chroma.x * p.uPixelStride);
        v = byteAt(p.vOffset + chroma.y * p.vStride + chroma.x * p.vPixelStride);
    }

    float yy;
    float cb;
    float cr;
    if (p.fullRange != 0) {
        yy = y / 255.0;
        cb = (u - 128.0) / 255.0;
        cr = (v - 128.0) / 255.0;
    } else {
        yy = max(0.0, y - 16.0) / 219.0;
        cb = (u - 128.0) / 224.0;
        cr = (v - 128.0) / 224.0;
    }

    vec3 rgb;
    if (p.colorStandard == 1) {
        rgb = vec3(
            yy + 1.5748 * cr,
            yy - 0.1873 * cb - 0.4681 * cr,
            yy + 1.8556 * cb
        );
    } else {
        rgb = vec3(
            yy + 1.4020 * cr,
            yy - 0.3441 * cb - 0.7141 * cr,
            yy + 1.7720 * cb
        );
    }
    outColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
