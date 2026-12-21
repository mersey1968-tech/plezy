#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D row0,row1,row2,lanczosBase;
out vec4 color;
void main(){
 ivec2 q=ivec2(gl_FragCoord.xy),p=q/3,phase=q-p*3;
 vec4 a=texelFetch(row0,p,0),b=texelFetch(row1,p,0),c=texelFetch(row2,p,0);
 float residual=phase.y==0?a[phase.x]:phase.y==1?b[phase.x]:c[phase.x];
 float y=clamp(texelFetch(lanczosBase,q,0).r+residual,a.a-.01,b.a+.01);
 color=vec4(y,0.,0.,1.);
}
