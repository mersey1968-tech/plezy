#include <jni.h>
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>
#include <dlfcn.h>
#include <cstring>
#include <string>
#include <array>
#include <memory>
#include "com_lite_shader.h"

namespace {
thread_local std::string initError;
// This is a GPU stage, not a second video player. All calls must be on the
// owning GL thread with its EGL context current. The caller owns the output
// framebuffer, viewport, scheduling, and display colour management.
bool extension(const char* name) {
    const auto* s=reinterpret_cast<const char*>(glGetString(GL_EXTENSIONS));
    if(!s)return false;
    size_t n=strlen(name);
    for(auto* p=s;(p=strstr(p,name));p+=n)
        if((p==s||p[-1]==' ')&&(p[n]==' '||!p[n]))return true;
    return false;
}
GLuint compile(GLenum type,const char* source) {
    GLuint s=glCreateShader(type);
    glShaderSource(s,1,&source,nullptr);glCompileShader(s);
    GLint ok=0;glGetShaderiv(s,GL_COMPILE_STATUS,&ok);
    if(!ok){
        char log[768]={};glGetShaderInfoLog(s,sizeof(log),nullptr,log);
        initError=std::string(type==GL_VERTEX_SHADER?"vertex: ":"fragment: ")+log;
        glDeleteShader(s);return 0;
    }return s;
}
struct Stage {
    EGLContext context=EGL_NO_CONTEXT;
    EGLDisplay display=EGL_NO_DISPLAY;
    GLuint program=0,vao=0,residual=0,mmr=0;
    bool ready=false;
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC client=nullptr;
    PFNEGLCREATEIMAGEKHRPROC create=nullptr;
    PFNEGLDESTROYIMAGEKHRPROC destroy=nullptr;
    PFNGLEGLIMAGETARGETTEXTURE2DOESPROC bind=nullptr;
    using From=AHardwareBuffer*(*)(JNIEnv*,jobject);
    From from=nullptr;
    bool current()const {return eglGetCurrentContext()==context&&eglGetCurrentDisplay()==display;}
    ~Stage() {
        if(!current())return;
        if(program)glDeleteProgram(program);
        if(vao)glDeleteVertexArrays(1,&vao);
        if(residual)glDeleteTextures(1,&residual);
        if(mmr)glDeleteTextures(1,&mmr);
    }
    GLint u(const char* name)const{return glGetUniformLocation(program,name);}
};
struct Imported {
    Stage& s;EGLImageKHR image=EGL_NO_IMAGE_KHR;GLuint tex=0;
    explicit Imported(Stage& stage):s(stage){}
    bool open(JNIEnv* env,jobject obj,int unit){
        auto* b=s.from(env,obj);
        if(!b)return false;
        auto cb=s.client(b);
        if(!cb)return false;
        const EGLint attrs[]={EGL_IMAGE_PRESERVED_KHR,EGL_TRUE,EGL_NONE};
        image=s.create(s.display,EGL_NO_CONTEXT,EGL_NATIVE_BUFFER_ANDROID,cb,attrs);
        if(image==EGL_NO_IMAGE_KHR)return false;
        glActiveTexture(GL_TEXTURE0+unit);glGenTextures(1,&tex);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES,tex);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        s.bind(GL_TEXTURE_EXTERNAL_OES,image);
        return glGetError()==GL_NO_ERROR;
    }
    ~Imported(){
        if(tex)glDeleteTextures(1,&tex);
        if(image!=EGL_NO_IMAGE_KHR)s.destroy(s.display,image);
    }
};
const char* vertex=R"(#version 300 es
out highp vec2 uv;
void main(){
  vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));
  uv=p;gl_Position=vec4(p*2.0-1.0,0.0,1.0);
})";
const char* prefix=R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
#extension GL_EXT_YUV_target : require
)";
const char* suffix=R"(
uniform highp __samplerExternal2DY2YEXT blSurface;
uniform highp __samplerExternal2DY2YEXT elSurface;
uniform highp vec4 blUv;
uniform highp vec4 elUv;
in highp vec2 uv;
out highp vec4 color;
void main(){
    vec3 bl=texture(blSurface,uv*blUv.xy+blUv.zw).rgb*1023.0;
    vec3 el=texture(elSurface,uv*elUv.xy+elUv.zw).rgb*1023.0;
    color=vec4(comLiteReconstruct(bl,el),1.0);
})";
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_edde746_plezy_exoplayer_ComLiteNative_create(JNIEnv*,jobject){
    initError.clear();
    auto s=std::make_unique<Stage>();
    s->context=eglGetCurrentContext();s->display=eglGetCurrentDisplay();
    if(s->context==EGL_NO_CONTEXT||s->display==EGL_NO_DISPLAY){initError="no current EGL context";return -1;}
    // Try the actual compiler, even if the driver's extension list is incomplete.
    const bool rawYuv=extension("GL_EXT_YUV_target");
    const bool external3=extension("GL_OES_EGL_image_external_essl3");
    s->from=reinterpret_cast<Stage::From>(dlsym(RTLD_DEFAULT,"AHardwareBuffer_fromHardwareBuffer"));
    s->client=reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(eglGetProcAddress("eglGetNativeClientBufferANDROID"));
    s->create=reinterpret_cast<PFNEGLCREATEIMAGEKHRPROC>(eglGetProcAddress("eglCreateImageKHR"));
    s->destroy=reinterpret_cast<PFNEGLDESTROYIMAGEKHRPROC>(eglGetProcAddress("eglDestroyImageKHR"));
    s->bind=reinterpret_cast<PFNGLEGLIMAGETARGETTEXTURE2DOESPROC>(eglGetProcAddress("glEGLImageTargetTexture2DOES"));
    if(!s->from||!s->client||!s->create||!s->destroy||!s->bind){
        initError="missing AHB/EGL import symbol: "+std::to_string(!s->from)+"/"+std::to_string(!s->client)+"/"+std::to_string(!s->create)+"/"+std::to_string(!s->destroy)+"/"+std::to_string(!s->bind);
        return -3;
    }
    std::string fragment=std::string(prefix)+kComLiteCore+suffix;
    GLuint vs=compile(GL_VERTEX_SHADER,vertex),fs=compile(GL_FRAGMENT_SHADER,fragment.c_str());
    if(!vs||!fs){if(vs)glDeleteShader(vs);if(fs)glDeleteShader(fs);
        initError=std::string("YUV=")+(rawYuv?"1":"0")+" ESSL3="+(external3?"1 ":"0 ")+initError;
        return -4;
    }
    s->program=glCreateProgram();glAttachShader(s->program,vs);glAttachShader(s->program,fs);
    glLinkProgram(s->program);glDeleteShader(vs);glDeleteShader(fs);
    GLint ok=0;glGetProgramiv(s->program,GL_LINK_STATUS,&ok);
    if(!ok){char log[768]={};glGetProgramInfoLog(s->program,sizeof(log),nullptr,log);initError=std::string("link: ")+log;return -5;}
    glGenVertexArrays(1,&s->vao);
    glGenTextures(1,&s->residual);glBindTexture(GL_TEXTURE_2D,s->residual);
    glTexStorage2D(GL_TEXTURE_2D,1,GL_R32I,1024,3);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
    glGenTextures(1,&s->mmr);glBindTexture(GL_TEXTURE_2D,s->mmr);
    glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA32F,6,24);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_NEAREST);
    GLenum err=glGetError();
    if(err!=GL_NO_ERROR){initError="LUT allocation GL error "+std::to_string(err);return -6;}
    return reinterpret_cast<jlong>(s.release());
}
extern "C" JNIEXPORT jint JNICALL
Java_com_edde746_plezy_exoplayer_ComLiteNative_upload(JNIEnv* env,jobject,jlong handle,
    jfloatArray mapping,jintArray lut,jboolean enabled){
    if(handle<=0||!mapping||env->GetArrayLength(mapping)!=726||
       (enabled&&(!lut||env->GetArrayLength(lut)!=3072)))return -1;
    auto& s=*reinterpret_cast<Stage*>(handle);
    if(!s.current())return -2;
    std::array<jfloat,726> a{};
    std::array<jint,3072> r{};
    env->GetFloatArrayRegion(mapping,0,a.size(),a.data());
    if(enabled)env->GetIntArrayRegion(lut,0,r.size(),r.data());
    if(env->ExceptionCheck())return -3;
    std::array<GLint,3> counts{};
    std::array<GLint,24> orders{};
    for(int i=0;i<3;i++)counts[i]=GLint(a[i]);
    for(int i=0;i<24;i++)orders[i]=GLint(a[30+i]);
    glUseProgram(s.program);
    glUniform1iv(s.u("comPivotCount[0]"),3,counts.data());
    glUniform1fv(s.u("comPivots[0]"),27,a.data()+3);
    glUniform1iv(s.u("comOrder[0]"),24,orders.data());
    glUniform4fv(s.u("comPoly[0]"),24,a.data()+54);
    glActiveTexture(GL_TEXTURE2);glBindTexture(GL_TEXTURE_2D,s.residual);
    glTexSubImage2D(GL_TEXTURE_2D,0,0,0,1024,3,GL_RED_INTEGER,GL_INT,r.data());
    glUniform1i(s.u("comResidual"),2);
    glActiveTexture(GL_TEXTURE3);glBindTexture(GL_TEXTURE_2D,s.mmr);
    glTexSubImage2D(GL_TEXTURE_2D,0,0,0,6,24,GL_RGBA,GL_FLOAT,a.data()+150);
    glUniform1i(s.u("comMmr"),3);
    glUniform1i(s.u("comResidualEnabled"),enabled?1:0);
    s.ready=glGetError()==GL_NO_ERROR;
    return s.ready?0:-4;
}
// Draws original reconstructed component codes (not RGB display pixels).
// Caller must provide a high-precision framebuffer and exact siting/crop.
// This entry point never targets a native DV window or claims DV output.
extern "C" JNIEXPORT jint JNICALL
Java_com_edde746_plezy_exoplayer_ComLiteNative_draw(JNIEnv* env,jobject,jlong handle,
    jobject bl,jobject el,jfloatArray transforms){
    if(handle<=0||!bl||!el||!transforms||env->GetArrayLength(transforms)!=8)return -1;
    auto& s=*reinterpret_cast<Stage*>(handle);
    if(!s.current()||!s.ready)return -2;
    std::array<jfloat,8> uv{};
    env->GetFloatArrayRegion(transforms,0,uv.size(),uv.data());
    if(env->ExceptionCheck())return -3;
    Imported b(s),e(s);
    if(!b.open(env,bl,0)||!e.open(env,el,1))return -4;
    glUseProgram(s.program);glBindVertexArray(s.vao);
    glUniform1i(s.u("blSurface"),0);glUniform1i(s.u("elSurface"),1);
    glUniform4fv(s.u("blUv"),1,uv.data());glUniform4fv(s.u("elUv"),1,uv.data()+4);
    glActiveTexture(GL_TEXTURE2);glBindTexture(GL_TEXTURE_2D,s.residual);
    glActiveTexture(GL_TEXTURE3);glBindTexture(GL_TEXTURE_2D,s.mmr);
    glDrawArrays(GL_TRIANGLES,0,3);
    // The caller retains both acquired decoder Images until the GPU fence
    // signals. Imported EGL textures are deleted, never CPU-read.
    return glGetError()==GL_NO_ERROR?0:-5;
}
extern "C" JNIEXPORT void JNICALL
Java_com_edde746_plezy_exoplayer_ComLiteNative_destroy(JNIEnv*,jobject,jlong handle){
    if(handle>0)delete reinterpret_cast<Stage*>(handle);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_edde746_plezy_exoplayer_ComLiteNative_lastError(JNIEnv* env,jobject){
    return env->NewStringUTF(initError.c_str());
}
