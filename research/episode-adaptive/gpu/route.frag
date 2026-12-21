#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D image;
out vec4 color;
void main(){
    vec3 z=texelFetch(image,ivec2(gl_FragCoord.xy),0).rgb;
    float energy=z.x+z.y;
    float coh=length(vec2(z.x-z.y,2.*z.z))/(energy+1e-7);
    float phi=mod(.5*atan(2.*z.z,z.x-z.y)+3.141592653589793,3.141592653589793);
    float f=phi*8./3.141592653589793;
    float confidence=clamp((coh-.12)/.65,0.,1.)*clamp((sqrt(max(energy,0.))-.004)/.027,0.,1.);
    color=vec4(mod(floor(f),8.),fract(f),confidence,1.);
}
