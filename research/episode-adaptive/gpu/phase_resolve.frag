#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D sourceLuma;
uniform highp sampler2D routing; // global weight = 1-c; orientations i/i+1 share c
uniform highp sampler2D weights; // row=expert*25+tap, column=phase
uniform highp sampler2D lanczosBase;
out vec4 color;
int reflectIndex(int x,int n){return x<0?-x:n<=x?2*n-2-x:x;}
float lumaAt(ivec2 p,ivec2 sz){
    return texelFetch(sourceLuma,ivec2(reflectIndex(p.x,sz.x),reflectIndex(p.y,sz.y)),0).r;
}
void main(){
    ivec2 q=ivec2(gl_FragCoord.xy),p=q/3,sz=textureSize(sourceLuma,0);
    ivec2 phase=q-p*3;
    int kp=phase.y*3+phase.x;
    vec3 route=texelFetch(routing,p,0).rgb;
    int k=int(route.x+.5);
    float f=route.y,c=route.z;
    float y=lumaAt(p,sz),delta=0.,lo=y,hi=y;
    for(int j=-2;j<=2;j++)for(int i=-2;i<=2;i++){
        float v=lumaAt(p+ivec2(i,j),sz);
        if(abs(i)<=1&&abs(j)<=1){lo=min(lo,v);hi=max(hi,v);}
        int t=(j+2)*5+i+2;
        float a=texelFetch(weights,ivec2(kp,t),0).r;
        float b=texelFetch(weights,ivec2(kp,(1+k)*25+t),0).r;
        float d=texelFetch(weights,ivec2(kp,(1+((k+1)%8))*25+t),0).r;
        delta+=4.*(v-y)*(a*(1.-c)+c*mix(b,d,f));
    }
    float base=texelFetch(lanczosBase,q,0).r;
    float result=clamp(base+clamp(delta,-.05,.05),lo-.01,hi+.01);
    color=vec4(result,0.,0.,1.);
}
