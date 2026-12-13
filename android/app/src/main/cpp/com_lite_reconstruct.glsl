// COM-Lite — GLES 3.0 reconstruction core.
// Contract: the caller supplies raw, unmodified 10-bit BL and EL codes at
// the correct reconstruction site. No implicit YUV-to-RGB conversion.
// The EL input must have been spatially resampled in the CODE domain,
// with the signalled layer/chroma siting, before rounding.
// Output is normalized reconstructed component codes, NOT a display RGB
// colour space. Output transport and display management are separate.
//
// Each RPU mapping is packed into uniforms; a signed R32I 1024x3 texture
// holds #61's residual LUT in 1/65536 code units. Upload on mapping changes.
// No intermediate render target, readback, or per-pixel CPU work here.
// This module is deliberately not enabled until the decoder surface and
// output contracts have been verified on the target Shield.
precision highp float;
precision highp int;
uniform highp isampler2D comResidual;
uniform int comPivotCount[3];
uniform float comPivots[27]; // component * 9 + pivot
// Eight pieces per component, each polynomial or MMR.
uniform int comOrder[24]; // 0 = polynomial, 1..3 = MMR order
uniform vec4 comPoly[24]; // x,y,z polynomial weights; x = MMR constant
// Three orders, two vec4s each: xyz and xy,xz,yz,xyz.
uniform highp sampler2D comMmr; // 6 columns x 24 rows, RGBA32F, nearest
uniform bool comResidualEnabled;

float comClampPivot(int c, float v) {
    int n = clamp(comPivotCount[c], 0, 9);
    if (n < 2) return clamp(v, 0.0, 1.0);
    return clamp(v, comPivots[c*9], comPivots[c*9+n-1]);
}

float comPredict(int c, vec3 x) {
    int n = clamp(comPivotCount[c], 0, 9);
    if (n < 2) return x[c];
    int seg = 0;
    for (int i=1; i<8; ++i) {
        if (i >= n-1) break;
        if (x[c] >= comPivots[c*9+i]) seg=i;
    }
    int piece = c*8+seg;
    int order = clamp(comOrder[piece], 0, 3);
    vec4 p = comPoly[piece];
    if (order == 0) {
        float a=x[c];
        return (p.z*a+p.y)*a+p.x;
    }
    vec4 products = vec4(x.x*x.y,x.x*x.z,x.y*x.z,x.x*x.y*x.z);
    vec3 a=x;
    vec4 b=products;
    float v=p.x;
    for (int k=0; k<3; ++k) {
        if (k>=order) break;
        v += dot(texelFetch(comMmr,ivec2(2*k,piece),0).xyz,a);
        v += dot(texelFetch(comMmr,ivec2(2*k+1,piece),0),b);
        a*=x; b*=products;
    }
    return v;
}

vec3 comLiteReconstruct(vec3 blCode, vec3 elCode) {
    vec3 x=blCode/1023.0;
    x=vec3(comClampPivot(0,x.x),comClampPivot(1,x.y),comClampPivot(2,x.z));
    vec3 outCode=vec3(comPredict(0,x),comPredict(1,x),comPredict(2,x));
    if (comResidualEnabled) {
        ivec3 e=ivec3(clamp(floor(elCode+0.5),0.0,1023.0));
        outCode+=vec3(texelFetch(comResidual,ivec2(e.x,0),0).r,
                      texelFetch(comResidual,ivec2(e.y,1),0).r,
                      texelFetch(comResidual,ivec2(e.z,2),0).r)/65536.0;
    }
    return clamp(outCode,0.0,1.0);
}
