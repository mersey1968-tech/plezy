#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <cstring>
#include <vector>
#include <cstdint>
#include <cerrno>
#include <dlfcn.h>
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/pixfmt.h>
#include <libavutil/mem.h>
}

namespace {
constexpr int grid=16, count=grid*grid;
jintArray ints(JNIEnv* env, const std::vector<jint>& v) {
  auto out=env->NewIntArray(v.size());
  if(out) env->SetIntArrayRegion(out,0,v.size(),v.data());
  return out;
}
bool has(const char* s,const char* token) {
  if(!s) return false;
  const size_t n=std::strlen(token);
  for(const char* p=s;(p=std::strstr(p,token));p+=n)
    if((p==s||p[-1]==' ')&&(p[n]==' '||p[n]==0)) return true;
  return false;
}
GLuint shader(GLenum type,const char* source) {
  GLuint s=glCreateShader(type);
  glShaderSource(s,1,&source,nullptr); glCompileShader(s);
  GLint ok=0; glGetShaderiv(s,GL_COMPILE_STATUS,&ok);
  if(!ok){glDeleteShader(s);return 0;} return s;
}
struct Gl {
  EGLDisplay d=EGL_NO_DISPLAY;
  EGLContext c=EGL_NO_CONTEXT;
  EGLSurface surface=EGL_NO_SURFACE;
  EGLImageKHR image=EGL_NO_IMAGE_KHR;
  PFNEGLDESTROYIMAGEKHRPROC destroy=nullptr;
  GLuint tex=0,program=0,vs=0,fs=0,fbo=0,target=0,vao=0;
  bool current=false;
  ~Gl(){
    if(current){
      if(vao)glDeleteVertexArrays(1,&vao);
      if(fbo)glDeleteFramebuffers(1,&fbo);
      if(target)glDeleteTextures(1,&target);
      if(tex)glDeleteTextures(1,&tex);
      if(program)glDeleteProgram(program);
      if(vs)glDeleteShader(vs);
      if(fs)glDeleteShader(fs);
      if(image!=EGL_NO_IMAGE_KHR&&destroy)destroy(d,image);
      eglMakeCurrent(d,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
    }
    if(surface!=EGL_NO_SURFACE)eglDestroySurface(d,surface);
    if(c!=EGL_NO_CONTEXT)eglDestroyContext(d,c);
    // EGL display is process-wide. Never terminate the main player's display.
    eglReleaseThread();
  }
};
const char* vert=R"(#version 300 es
out highp vec2 uv;
void main(){
  vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));
  uv=p;
  gl_Position=vec4(p*2.0-1.0,0.0,1.0);
})";
const char* frag=R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
#extension GL_EXT_YUV_target : require
precision highp float;
precision highp int;
uniform highp __samplerExternal2DY2YEXT source;
in highp vec2 uv;
out vec4 result;
void main(){
  float y=texture(source,uv).r;
  uint q=uint(clamp(floor(y*1023.0+0.5),0.0,1023.0));
  result=vec4(float(q&255u),float(q>>8),0.0,255.0)/255.0;
})";
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_edde746_plezy_exoplayer_FelGpuNative_sample(JNIEnv* env,jobject,jobject buffer){
  // All work is on the probe worker's own context; the main renderer is never current here.
  if(!buffer)return ints(env,{-1});
  // Resolve API-26 symbols dynamically; app still supports API 25.
  using From = AHardwareBuffer*(*)(JNIEnv*,jobject);
  using Describe = void(*)(const AHardwareBuffer*,AHardwareBuffer_Desc*);
  auto from=reinterpret_cast<From>(dlsym(RTLD_DEFAULT,"AHardwareBuffer_fromHardwareBuffer"));
  auto describe=reinterpret_cast<Describe>(dlsym(RTLD_DEFAULT,"AHardwareBuffer_describe"));
  if(!from||!describe)return ints(env,{-16});
  auto* ahb=from(env,buffer);
  if(!ahb)return ints(env,{-2});
  AHardwareBuffer_Desc desc{}; describe(ahb,&desc);
  Gl g;
  g.d=eglGetDisplay(EGL_DEFAULT_DISPLAY);
  if(g.d==EGL_NO_DISPLAY||!eglInitialize(g.d,nullptr,nullptr))return ints(env,{-3});
  if(!eglBindAPI(EGL_OPENGL_ES_API))return ints(env,{-4});
  EGLint attrs[]={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT_KHR,
    EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_ALPHA_SIZE,8,EGL_NONE};
  EGLConfig cfg{}; EGLint n=0;
  if(!eglChooseConfig(g.d,attrs,&cfg,1,&n)||n<1)return ints(env,{-5});
  EGLint ca[]={EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
  g.c=eglCreateContext(g.d,cfg,EGL_NO_CONTEXT,ca);
  EGLint sa[]={EGL_WIDTH,grid,EGL_HEIGHT,grid,EGL_NONE};
  g.surface=eglCreatePbufferSurface(g.d,cfg,sa);
  if(g.c==EGL_NO_CONTEXT||g.surface==EGL_NO_SURFACE||!eglMakeCurrent(g.d,g.surface,g.surface,g.c))
    return ints(env,{-6});
  g.current=true;
  const auto* ext=reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
  if(!has(ext,"GL_EXT_YUV_target")||!has(ext,"GL_OES_EGL_image_external_essl3"))
    return ints(env,{-7,(jint)desc.format});
  auto client=reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(eglGetProcAddress("eglGetNativeClientBufferANDROID"));
  auto create=reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
  g.destroy=reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
  auto bind=reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(eglGetProcAddress("glEGLImageTargetTexture2DOES"));
  if(!client||!create||!g.destroy||!bind)return ints(env,{-8});
  EGLClientBuffer cb=client(ahb);
  if(!cb)return ints(env,{-9});
  EGLint ia[]={EGL_IMAGE_PRESERVED_KHR,EGL_TRUE,EGL_NONE};
  g.image=create(g.d,EGL_NO_CONTEXT,EGL_NATIVE_BUFFER_ANDROID,cb,ia);
  if(g.image==EGL_NO_IMAGE_KHR)return ints(env,{-10,(jint)eglGetError()});
  g.vs=shader(GL_VERTEX_SHADER,vert);g.fs=shader(GL_FRAGMENT_SHADER,frag);
  if(!g.vs||!g.fs)return ints(env,{-11});
  g.program=glCreateProgram();glAttachShader(g.program,g.vs);glAttachShader(g.program,g.fs);glLinkProgram(g.program);
  GLint ok=0;glGetProgramiv(g.program,GL_LINK_STATUS,&ok);if(!ok)return ints(env,{-12});
  glActiveTexture(GL_TEXTURE0);glGenTextures(1,&g.tex);glBindTexture(GL_TEXTURE_EXTERNAL_OES,g.tex);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
  glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
  bind(GL_TEXTURE_EXTERNAL_OES,g.image);
  GLenum err=glGetError();if(err!=GL_NO_ERROR)return ints(env,{-13,(jint)err});
  glGenTextures(1,&g.target);glBindTexture(GL_TEXTURE_2D,g.target);
  glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA8,grid,grid);
  glGenFramebuffers(1,&g.fbo);glBindFramebuffer(GL_FRAMEBUFFER,g.fbo);
  glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,g.target,0);
  if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)return ints(env,{-14});
  glDisable(GL_DITHER);glDisable(GL_BLEND);glViewport(0,0,grid,grid);
  glGenVertexArrays(1,&g.vao);glBindVertexArray(g.vao);
  glUseProgram(g.program);glUniform1i(glGetUniformLocation(g.program,"source"),0);
  glDrawArrays(GL_TRIANGLES,0,3);
  uint8_t rgba[count*4]{};
  glReadPixels(0,0,grid,grid,GL_RGBA,GL_UNSIGNED_BYTE,rgba);
  err=glGetError();if(err!=GL_NO_ERROR)return ints(env,{-15,(jint)err});
  std::vector<jint> out;out.reserve(count+3);out.push_back(0);out.push_back(desc.width);out.push_back(desc.height);
  for(int i=0;i<count;i++)out.push_back(rgba[i*4]+256*rgba[i*4+1]);
  return ints(env,out);
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_edde746_plezy_exoplayer_FelGpuNative_reference(JNIEnv* env,jobject,jobjectArray units,jlongArray times,jbyteArray csd){
  // FFmpeg software HEVC reference, bounded input; exact 10-bit planar luma only.
  std::vector<jlong> result;
  const AVCodec* decoder=avcodec_find_decoder(AV_CODEC_ID_HEVC);
  AVCodecContext* c=decoder?avcodec_alloc_context3(decoder):nullptr;
  AVPacket* packet=av_packet_alloc(); AVFrame* frame=av_frame_alloc();
  if(c&&packet&&frame&&units&&times&&csd){
    const int extra=env->GetArrayLength(csd);
    c->extradata=(uint8_t*)av_mallocz(extra+AV_INPUT_BUFFER_PADDING_SIZE);
    c->extradata_size=extra;c->thread_count=2;c->pkt_timebase={1,1000000};
    if(c->extradata){
      env->GetByteArrayRegion(csd,0,extra,reinterpret_cast<jbyte*>(c->extradata));
      if(avcodec_open2(c,decoder,nullptr)>=0){
        auto drain=[&](){
          while(avcodec_receive_frame(c,frame)>=0){
            if(frame->format==AV_PIX_FMT_YUV420P10LE&&frame->width==1920&&frame->height==1080&&
               frame->data[0]&&frame->pts!=AV_NOPTS_VALUE){
              result.push_back(frame->pts);
              for(int y=0;y<grid;y++)for(int x=0;x<grid;x++){
                int yy=(2*y+1)*frame->height/(2*grid),xx=(2*x+1)*frame->width/(2*grid);
                const uint8_t* p=frame->data[0]+yy*frame->linesize[0]+2*xx;
                result.push_back(p[0]+256*p[1]);
              }
            }
            av_frame_unref(frame);
          }
        };
        int n=env->GetArrayLength(units);if(n>env->GetArrayLength(times))n=env->GetArrayLength(times);if(n>32)n=32;
        for(int i=0;i<n;i++){
          auto bytes=(jbyteArray)env->GetObjectArrayElement(units,i);if(!bytes)continue;
          const int len=env->GetArrayLength(bytes);jlong pts=0;env->GetLongArrayRegion(times,i,1,&pts);
          if(av_new_packet(packet,len)>=0){
            env->GetByteArrayRegion(bytes,0,len,reinterpret_cast<jbyte*>(packet->data));
            packet->pts=pts;packet->dts=AV_NOPTS_VALUE;
            int ret=avcodec_send_packet(c,packet);
            if(ret==AVERROR(EAGAIN)){drain();avcodec_send_packet(c,packet);}
            av_packet_unref(packet);drain();
          }
          env->DeleteLocalRef(bytes);
        }
        avcodec_send_packet(c,nullptr);drain();
      }
    }
  }
  av_frame_free(&frame);av_packet_free(&packet);avcodec_free_context(&c);
  auto out=env->NewLongArray(result.size());
  if(out&&!result.empty())env->SetLongArrayRegion(out,0,result.size(),result.data());
  return out;
}
