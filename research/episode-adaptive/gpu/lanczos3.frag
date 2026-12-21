#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D image;
uniform int axis;
out vec4 color;
float sinc(float x){return abs(x)<1e-6?1.:sin(3.141592653589793*x)/(3.141592653589793*x);}
void main(){
    ivec2 p=ivec2(gl_FragCoord.xy),sz=textureSize(image,0);
    float f=(float(axis==0?p.x:p.y)+.5)/3.-.5;
    int l=int(floor(f))-2;
    float v=0.,total=0.;
    for(int i=0;i<6;i++){
        int q=l+i;float d=f-float(q);
        if(q<0||q>=(axis==0?sz.x:sz.y)||abs(d)>=3.)continue;
        float w=sinc(d)*sinc(d/3.);
        v+=w*texelFetch(image,axis==0?ivec2(q,p.y):ivec2(p.x,q),0).r;total+=w;
    }
    color=vec4(v/total,0.,0.,1.);
}
