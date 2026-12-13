// Experimental Shield-only FEL reconstruction. Input is unprotected,
 // app-owned MediaCodec AHBs. Output is offscreen 12-bit 4:2:0 component
 // codes, not HDMI/Dolby Vision transport. No claim of reference conformance.
#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <arm_neon.h>
#include <sys/mman.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <dlfcn.h>
#include <algorithm>
#include <array>
#include <cstdint>
#include <chrono>
#include <thread>
#include <vector>

namespace {
struct NativeHandle {int version,numFds,numInts;int data[0];};
using GetHandle=const NativeHandle*(*)(const AHardwareBuffer*);
struct DmaSync {uint64_t flags;};
#define DMA_SYNC _IOW('b',0,DmaSync)
struct Map {
  int fd=-1,w=0,h=0;size_t size=0,uv=0;
  const uint8_t* data=nullptr;bool synced=false;
  int open(JNIEnv* env,jobject buffer,int width,int height) {
    // App still targets minSdk 24; resolve API26 symbols only on supported devices.
    using FromJava=AHardwareBuffer*(*)(JNIEnv*,jobject);
    using Describe=void(*)(const AHardwareBuffer*,AHardwareBuffer_Desc*);
    static void* androidLib=dlopen("libandroid.so",RTLD_NOW|RTLD_LOCAL);
    static auto from=androidLib?reinterpret_cast<FromJava>(dlsym(androidLib,"AHardwareBuffer_fromHardwareBuffer")):nullptr;
    static auto describe=androidLib?reinterpret_cast<Describe>(dlsym(androidLib,"AHardwareBuffer_describe")):nullptr;
    if(!from||!describe)return -8;
    auto b=from(env,buffer);
    if(!b)return -1;
    AHardwareBuffer_Desc d{};describe(b,&d);
    if(d.usage&AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT)return -2;
    if(d.format!=0x10b||d.width!=unsigned(width)||d.height!=unsigned(height)||d.stride!=unsigned(width))return -3;
    static void* lib=dlopen("libnativewindow.so",RTLD_NOW|RTLD_LOCAL);
    static auto get=lib?reinterpret_cast<GetHandle>(dlsym(lib,"AHardwareBuffer_getNativeHandle")):nullptr;
    auto n=get?get(b):nullptr;
    if(!n||n->version!=12||n->numFds!=2||n->numInts<0||n->numInts>256)return -4;
    fd=n->data[1];w=width;h=height;
    size=w==3840?25165824:6291456;uv=w==3840?16777216:4194304;
    if(lseek(fd,0,SEEK_END)!=off_t(size))return -5;
    void* p=mmap(nullptr,size,PROT_READ,MAP_SHARED,fd,0);
    if(p==MAP_FAILED)return -6;
    data=static_cast<const uint8_t*>(p);
    DmaSync s{1};if(ioctl(fd,DMA_SYNC,&s)<0)return -7;
    synced=true;return 0;
  }
  bool close(){
    bool ok=true;
    if(synced){DmaSync s{5};ok=ioctl(fd,DMA_SYNC,&s)==0;synced=false;}
    if(data){munmap(const_cast<uint8_t*>(data),size);data=nullptr;}
    return ok;
  }
  ~Map(){close();}
  Map()=default;Map(const Map&)=delete;Map& operator=(const Map&)=delete;
  // Read one row of 10-bit codes from the measured GOB=2 layout. Only
  // row-size scratch, no full frame detiling or RGB conversion.
  void row(bool chroma,int y,uint16_t* out)const {
    y=std::clamp(y,0,(chroma?h/2:h)-1);
    const size_t pitch=size_t(w)*2;
    const uint8_t* src=data+(chroma?uv:0)+size_t(y/16)*pitch*16+
      (y%16/8)*512+(y%8/2)*64+(y%2)*16;
    for(int x=0;x<w;x+=32,src+=1024){
      vst1q_u16(out+x,vshrq_n_u16(vreinterpretq_u16_u8(vld1q_u8(src)),6));
      vst1q_u16(out+x+8,vshrq_n_u16(vreinterpretq_u16_u8(vld1q_u8(src+32)),6));
      vst1q_u16(out+x+16,vshrq_n_u16(vreinterpretq_u16_u8(vld1q_u8(src+256)),6));
      vst1q_u16(out+x+24,vshrq_n_u16(vreinterpretq_u16_u8(vld1q_u8(src+288)),6));
    }
  }
};
struct Mapping {
  std::array<int64_t,727> a{};
  std::array<int,6144> r{};
  int piv[3][9]{},n[3]{},seg[3][1024]{},clip[3][1024]{},poly[3][1024]{};
  bool init(){
    if(a[726]<15||a[726]>32)return false;
    for(int c=0;c<3;c++){
      n[c]=int(a[c]);if(n[c]<2||n[c]>9)return false;
      for(int j=0;j<n[c];j++){
        auto q=a[3+c*9+j];if(q<0||q>1023||(j&&q<=piv[c][j-1]))return false;
        piv[c][j]=int(q);
      }
      for(int j=0;j<n[c]-1;j++){
        int64_t o=a[30+c*8+j];if(o<0||o>3||(c==0&&o!=0))return false;
      }
      for(int x=0;x<1024;x++){
        int p=0;while(p<n[c]-2&&x>=piv[c][p+1])++p;
        int k=c*8+p;seg[c][x]=k;
        int z=std::clamp(x,piv[c][0],piv[c][n[c]-1]);clip[c][x]=z;
        const int64_t* co=&a[54+4*k];
        int64_t v=co[0]*(1LL<<20)+co[1]*z*1024+co[2]*z*z;
        poly[c][x]=int(std::clamp<int64_t>(v<0?0:v>>(4+a[726]),0,65535));
      }
    }
    for(size_t i=54;i<726;i++)if(a[i]<-(1LL<<36)||a[i]>(1LL<<36))return false;
    return true;
  }
  int predict(int c,int y,int u,int v)const {
    int z=c==1?u:c==2?v:y,k=seg[c][z],order=int(a[30+k]);
    if(!order)return poly[c][z];
    int64_t x=clip[0][y],b=clip[1][u],d=clip[2][v];
    int64_t t[7]={x*1024,b*1024,d*1024,x*b,x*d,b*d,(x*b*d)>>10};
    int64_t power[7];std::copy(t,t+7,power);
    int64_t sum=a[54+4*k]*(1LL<<20);
    for(int j=0;j<order;j++){
      const auto* co=&a[150+k*24+j*8];
      for(int i=0;i<7;i++)sum+=co[i<3?i:i+1]*power[i];
      if(j+1<order)for(int i=0;i<7;i++)power[i]=(power[i]*t[i])>>20;
    }
    return int(std::clamp<int64_t>(sum<0?0:sum>>(4+a[726]),0,65535));
  }
};
struct Scratch {
  std::vector<uint16_t> r0,r1,r2,r3,v,up,b0,b1,buv;
  Scratch():r0(1920),r1(1920),r2(1920),r3(1920),v(1920),up(3840),
    b0(3840),b1(3840),buv(3840){}
  void residualRow(const Map& el,bool chroma,int y) {
    int n=y/2;
    if(!chroma){
      int off=(y&1)?-1:-2;
      el.row(false,n+off,r0.data());el.row(false,n+off+1,r1.data());
      el.row(false,n+off+2,r2.data());el.row(false,n+off+3,r3.data());
      for(int x=0;x<1920;x++){
        int a=(y&1)?(-9*r0[x]+111*r1[x]+29*r2[x]-3*r3[x]):
          (-3*r0[x]+29*r1[x]+111*r2[x]-9*r3[x]);
        v[x]=uint16_t(std::clamp((a+64)>>7,0,65535));
      }
    }else{
      el.row(true,n,r0.data());el.row(true,n+((y&1)?1:-1),r1.data());
      for(int x=0;x<1920;x++)v[x]=(3*r0[x]+r1[x]+2)>>2;
    }
    int comps=chroma?2:1,words=1920/comps;
    constexpr int kernel[8]={22,94,-524,2456,2456,-524,94,22};
    for(int x=0;x<words;x++)for(int c=0;c<comps;c++){
      up[(2*x)*comps+c]=v[x*comps+c];
      int sum=2048;
      for(int k=0;k<8;k++)sum+=kernel[k]*v[std::clamp(x+k-3,0,words-1)*comps+c];
      up[(2*x+1)*comps+c]=uint16_t(std::clamp(sum>>12,0,65535));
    }
  }
};
static int out12(int pred,int residual){return std::clamp((pred+residual+8)>>4,0,4095);}
struct Counts {uint64_t changed=0,low=0;};
static void band(const Map& b,const Map& e,const Mapping& m,uint16_t* out,int start,int end,Counts& counts){
  Scratch s;
  constexpr int W=3840,H=2160;
  for(int y=start;y<end;y+=2){
    b.row(false,y,s.b0.data());b.row(false,y+1,s.b1.data());
    for(int k=0;k<2;k++){
      s.residualRow(e,false,y+k);auto* row=k?s.b1.data():s.b0.data();
      auto* dst=out+size_t(y+k)*W;
      for(int x=0;x<W;x++){
        int p=m.poly[0][row[x]],r=m.r[std::min<int>(2047,s.up[x])],z=out12(p,r);
        dst[x]=z;counts.changed+=z!=out12(p,0);counts.low+=(z&3)!=0;
      }
    }
    b.row(true,y/2,s.buv.data());s.residualRow(e,true,y/2);
    uint16_t* dst=out+size_t(W)*H+size_t(y/2)*W;
    for(int x=0;x<W;x+=2){
      int xm=std::max(0,x-1),xp=std::min(W-1,x+1);
      int ya=(s.b0[xm]+2*s.b0[x]+s.b0[xp]+2)>>2;
      int yb=(s.b1[xm]+2*s.b1[x]+s.b1[xp]+2)>>2;
      int l=(ya+yb+1)>>1,u=s.buv[x],v=s.buv[x+1];
      for(int c=1;c<=2;c++){
        int p=m.predict(c,l,u,v);
        int r=m.r[c*2048+std::min<int>(2047,s.up[x+c-1])],z=out12(p,r);
        dst[x+c-1]=z;counts.changed+=z!=out12(p,0);counts.low+=(z&3)!=0;
      }
    }
  }
}
jlongArray result(JNIEnv* env,jlong status,jlong ms=0,jlong changed=0,jlong low=0,jlong digest=0){
  jlong a[5]={status,ms,changed,low,digest};
  auto arr=env->NewLongArray(5);if(arr)env->SetLongArrayRegion(arr,0,5,a);return arr;
}
}
extern "C" JNIEXPORT jlongArray JNICALL Java_com_edde746_plezy_exoplayer_TegraFelNative_compose(
 JNIEnv* env,jobject,jobject bl,jobject el,jlongArray coeff,jintArray lut){
  if(!coeff||env->GetArrayLength(coeff)!=727||!lut||env->GetArrayLength(lut)!=6144)return result(env,-20);
  Mapping m;
  env->GetLongArrayRegion(coeff,0,727,reinterpret_cast<jlong*>(m.a.data()));
  env->GetIntArrayRegion(lut,0,6144,reinterpret_cast<jint*>(m.r.data()));
  if(env->ExceptionCheck())return nullptr;
  if(!m.init())return result(env,-21);
  auto start=std::chrono::steady_clock::now();
  Map b,e;int err=b.open(env,bl,3840,2160);if(err)return result(env,-100+err);
  err=e.open(env,el,1920,1080);if(err)return result(env,-200+err);
  try{
    // One final reconstructed YUV420 frame, no intermediate full-frame copy.
    static thread_local std::vector<uint16_t> output(3840*2160*3/2);
    std::array<Counts,4> counts{};
    // Parallelize contiguous even row bands. Always join workers before
    // returning the decoder buffers. Catch thread launch failures.
    std::array<std::thread,3> workers;
    int launched=0;
    try{
      for(int k=0;k<3;k++){
        workers[k]=std::thread([&,k]{band(b,e,m,output.data(),k*540,(k+1)*540,counts[k]);});launched++;
      }
      band(b,e,m,output.data(),1620,2160,counts[3]);
    }catch(...){for(int k=0;k<launched;k++)workers[k].join();return result(env,-22);}
    for(int k=0;k<launched;k++)workers[k].join();
    uint64_t changed=0,low=0,digest=2166136261u;
    for(const auto& q:counts){changed+=q.changed;low+=q.low;}
    for(size_t i=0;i<output.size();i+=97)digest=(digest^output[i])*16777619u;
    bool bok=b.close(),eok=e.close();if(!bok||!eok)return result(env,-23);
    auto micros=std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now()-start).count();
    return result(env,0,micros,changed,low,digest&0x7fffffff);
  }catch(...){return result(env,-24);}
}
