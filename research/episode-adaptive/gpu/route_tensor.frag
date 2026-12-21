#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D image;
uniform int axis; // 0: horizontal, 1: vertical
uniform int stage; // 0: gaussian 0.55; 1: tensor gaussian 1.0
out vec4 color;
int mirror(int a,int n){return a<0?-a-1:a>=n?2*n-a-1:a;}
void main(){
    ivec2 p=ivec2(gl_FragCoord.xy),sz=textureSize(image,0);
    vec3 v=vec3(0.);float total=0.;
    float sigma=stage==0?.55:1.;
    int radius=stage==0?2:4;
    for(int k=-4;k<=4;k++){
        if(abs(k)>radius)continue;
        ivec2 q=p+(axis==0?ivec2(k,0):ivec2(0,k));
        q=ivec2(mirror(q.x,sz.x),mirror(q.y,sz.y));
        float w=exp(-.5*float(k*k)/(sigma*sigma));
        v+=w*texelFetch(image,q,0).rgb;total+=w;
    }
    color=vec4(v/total,1.);
}
