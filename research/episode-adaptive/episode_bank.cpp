// Episode-specific phase-bank calibration. C++17, no runtime dependencies.
// Input is normalized luma, cropped to multiples of 3, 20 selected frames.
// Output layout: orientation expert, 5x5 residual tap, 3x3 subpixel phase.
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <random>
#include <stdexcept>
#include <vector>
namespace shining {
constexpr int D=25,K=9,P=9;
using V=std::vector<float>;
constexpr float pi=3.14159265358979323846f;
int reflect(int i,int n){ while(i<0||i>=n){i=i<0?-i-1:2*n-i-1;}return i; }
float sample(const V& a,int w,int h,int x,int y){return a[reflect(y,h)*w+reflect(x,w)];}
float clip(float x,float a,float b){return std::max(a,std::min(b,x));}
V gauss(const V& a,int w,int h,float sigma){
 if(sigma==0)return a;
 int r=int(4*sigma+.5f);V k(2*r+1),b(a.size()),c(a.size());
 float sum=0;for(int j=-r;j<=r;j++){k[j+r]=std::exp(-.5f*j*j/(sigma*sigma));sum+=k[j+r];}
 for(auto& v:k)v/=sum;
 for(int y=0;y<h;y++)for(int x=0;x<w;x++){float q=0;for(int j=-r;j<=r;j++)q+=k[j+r]*sample(a,w,h,x+j,y);b[y*w+x]=q;}
 for(int y=0;y<h;y++)for(int x=0;x<w;x++){float q=0;for(int j=-r;j<=r;j++)q+=k[j+r]*sample(b,w,h,x,y+j);c[y*w+x]=q;}
 return c;
}
float lanczos(float x){x=std::abs(x);if(x>=3)return 0;if(x<1e-7)return 1;return std::sin(pi*x)*std::sin(pi*x/3)/(pi*pi*x*x/3);}
struct Axis{int ix[6];float k[6];};
std::vector<Axis> axis(int w){
 std::vector<Axis> a(w*3);
 for(int x=0;x<w*3;x++){float f=(x+.5f)/3-.5f;int l=int(std::floor(f))-2;float sum=0;for(int j=0;j<6;j++){int i=l+j;a[x].ix[j]=std::max(0,std::min(w-1,i));a[x].k[j]=i<0||i>=w?0:lanczos(f-i);sum+=a[x].k[j];}for(auto& k:a[x].k)k/=sum;}
 return a;
}
struct Stats{std::array<double,D*D> A{};std::array<double,D*P> B{};double mass=0;
 void add(const std::array<float,D>& x,const std::array<float,P>& y,double wt){
  if(wt<1e-4)return;mass+=wt;
  for(int i=0;i<D;i++){double q=x[i]*wt;for(int j=0;j<D;j++)A[i*D+j]+=q*x[j];for(int j=0;j<P;j++)B[i*P+j]+=q*y[j];}
 }
};
std::array<double,D*P> fit(Stats s,double ridge,const std::array<double,D*P>& prior={}){
 for(int i=0;i<D;i++){s.A[i*D+i]+=ridge;for(int p=0;p<P;p++)s.B[i*P+p]+=ridge*prior[i*P+p];}
 for(int i=0;i<D;i++){double v=s.A[i*D+i];if(v<1e-12)throw std::runtime_error("singular fit");for(int j=i;j<D;j++)s.A[i*D+j]/=v;for(int p=0;p<P;p++)s.B[i*P+p]/=v;
  for(int k=0;k<D;k++){if(k==i)continue;double f=s.A[k*D+i];for(int j=i;j<D;j++)s.A[k*D+j]-=f*s.A[i*D+j];for(int p=0;p<P;p++)s.B[k*P+p]-=f*s.B[i*P+p];}
 }return s.B;
}
class Calibrator{
 std::array<Stats,K> experts{};Stats global;std::mt19937 rng{121221};
 int count=0;
public:
 void add(const V& ref,int W,int H){
  if(W<30||H<30||W%3||H%3||ref.size()!=size_t(W*H))throw std::invalid_argument("luma size");
  int w=W/3,h=H/3;auto ax=axis(w),ay=axis(h);
  for(int condition=0;condition<2;condition++){
   V smooth=condition?gauss(ref,W,H,.65f):ref;
   V a(w*h);std::normal_distribution<float> noise(0,.005f);
   for(int y=0;y<h;y++)for(int x=0;x<w;x++){float q=0;for(int j=0;j<3;j++)for(int i=0;i<3;i++)q+=smooth[(3*y+j)*W+3*x+i];q/=9;if(condition)q+=noise(rng);a[y*w+x]=std::round(clip(q,0,1)*255)/255;}
   V sm=gauss(a,w,h,.55f),xx(w*h),yy(w*h),xy(w*h);
   for(int y=0;y<h;y++)for(int x=0;x<w;x++){float gx=(sample(sm,w,h,x+1,y)-sample(sm,w,h,x-1,y))*.5f,gy=(sample(sm,w,h,x,y+1)-sample(sm,w,h,x,y-1))*.5f;int i=y*w+x;xx[i]=gx*gx;yy[i]=gy*gy;xy[i]=gx*gy;}
   xx=gauss(xx,w,h,1);yy=gauss(yy,w,h,1);xy=gauss(xy,w,h,1);
   std::uniform_int_distribution<int> pick(0,w*h-1);
   for(int n=0;n<600;n++){int i=pick(rng),x=i%w,y=i/w;
    std::array<float,D> X{};std::array<float,P> Y{};
    for(int j=-2;j<=2;j++)for(int k=-2;k<=2;k++)X[(j+2)*5+k+2]=4*(sample(a,w,h,x+k,y+j)-a[i]);
    for(int py=0;py<3;py++)for(int px=0;px<3;px++){
     int rx=x*3+px,ry=y*3+py;float base=0;for(int j=0;j<6;j++)for(int k=0;k<6;k++)base+=ay[ry].k[j]*ax[rx].k[k]*a[ay[ry].ix[j]*w+ax[rx].ix[k]];
     Y[py*3+px]=ref[ry*W+rx]-base;
    }
    float energy=xx[i]+yy[i],coh=std::sqrt((xx[i]-yy[i])*(xx[i]-yy[i])+4*xy[i]*xy[i])/(energy+1e-7f);
    float phi=.5f*std::atan2(2*xy[i],xx[i]-yy[i]);if(phi<0)phi+=pi;
    float f=phi*8/pi;int k=int(std::floor(f))%8;float frac=f-std::floor(f);
    float c=clip((coh-.12f)/.65f,0,1)*clip((std::sqrt(energy)-.004f)/.027f,0,1);
    global.add(X,Y,1);experts[0].add(X,Y,1-c);experts[1+k].add(X,Y,c*(1-frac));experts[1+(k+1)%8].add(X,Y,c*frac);
   }
  }
  count++;
 }
 std::vector<float> finish()const{
  if(count!=20)throw std::runtime_error("expected twenty frames");
  auto prior=fit(global,global.mass*.00006);std::vector<float> out;
  for(auto& e:experts){auto a=e.mass<1?prior:fit(e,e.mass*.00008,prior);for(auto x:a)out.push_back(float(x));}
  return out;
 }
};
}
#ifdef SHINING_CALIBRATION_CLI
int main(int argc,char**argv){
 if(argc!=3)return 2;
 int w=std::atoi(argv[1]),h=std::atoi(argv[2]);
 if(w<30||h<30||w>1920||h>1080||w%3||h%3)return 2;
 shining::Calibrator c;std::vector<unsigned char> raw(w*h);shining::V frame(w*h);
 for(int n=0;n<20;n++){if(std::fread(raw.data(),1,raw.size(),stdin)!=raw.size())return 3;for(size_t i=0;i<raw.size();i++)frame[i]=raw[i]/255.f;c.add(frame,w,h);}
 auto bank=c.finish();return std::fwrite(bank.data(),sizeof(float),bank.size(),stdout)==bank.size()?0:4;
}
#endif
