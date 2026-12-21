#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D sourceLuma;
uniform highp sampler2D routing;
uniform highp sampler2D packedWeights;
layout(location=0)out vec4 row0;
layout(location=1)out vec4 row1;
layout(location=2)out vec4 row2;
int reflectIndex(int x,int n){return x<0?-x:n<=x?2*n-2-x:x;}
float lumaAt(ivec2 p,ivec2 sz){return texelFetch(sourceLuma,ivec2(reflectIndex(p.x,sz.x),reflectIndex(p.y,sz.y)),0).r;}
vec3 coeff(int row,int tap,int k,float c,float f){
 vec3 a=texelFetch(packedWeights,ivec2(row,tap),0).rgb;
 if(c<=0.)return a;
 vec3 b=texelFetch(packedWeights,ivec2(row,(1+k)*25+tap),0).rgb;
 vec3 d=texelFetch(packedWeights,ivec2(row,(1+(k+1)%8)*25+tap),0).rgb;
 return mix(a,mix(b,d,f),c);
}
void main(){
 ivec2 p=ivec2(gl_FragCoord.xy),sz=textureSize(sourceLuma,0);
 vec3 route=texelFetch(routing,p,0).rgb;int k=int(route.x+.5);float f=route.y,c=route.z;
 float y=lumaAt(p,sz),lo=y,hi=y;vec3 a=vec3(0),b=vec3(0),d=vec3(0);
 for(int j=-2;j<=2;j++)for(int i=-2;i<=2;i++){
  float v=lumaAt(p+ivec2(i,j),sz);
  if(abs(i)<=1&&abs(j)<=1){lo=min(lo,v);hi=max(hi,v);}
  int t=(j+2)*5+i+2;float x=4.*(v-y);
  a+=x*coeff(0,t,k,c,f);b+=x*coeff(1,t,k,c,f);d+=x*coeff(2,t,k,c,f);
 }
 row0=vec4(clamp(a,-.05,.05),lo);
 row1=vec4(clamp(b,-.05,.05),hi);
 row2=vec4(clamp(d,-.05,.05),1.);
}
