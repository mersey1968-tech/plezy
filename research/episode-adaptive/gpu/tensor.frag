#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D image;
out vec4 color;
void main(){
    ivec2 p=ivec2(gl_FragCoord.xy),sz=textureSize(image,0);
    ivec2 l=max(p-ivec2(1,0),ivec2(0)),r=min(p+ivec2(1,0),sz-1);
    ivec2 b=max(p-ivec2(0,1),ivec2(0)),t=min(p+ivec2(0,1),sz-1);
    float gx=(texelFetch(image,r,0).r-texelFetch(image,l,0).r)/float(max(r.x-l.x,1));
    float gy=(texelFetch(image,t,0).r-texelFetch(image,b,0).r)/float(max(t.y-b.y,1));
    color=vec4(gx*gx,gy*gy,gx*gy,1.);
}
