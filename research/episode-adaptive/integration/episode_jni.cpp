#include <jni.h>
#include "episode_bank.cpp"
extern "C" JNIEXPORT jfloatArray JNICALL Java_com_example_liteplayer_EpisodeAdaptive_nativeFit(
 JNIEnv* env,jobject,jbyteArray bytes,jint w,jint h) {
 try {
  if(!bytes||w<30||h<30||w>1920||h>1080||w%3||h%3)return nullptr;
  int size=w*h; if(env->GetArrayLength(bytes)!=20*size)return nullptr;
  shining::Calibrator c;std::vector<jbyte> raw(size);shining::V f(size);
  for(int k=0;k<20;k++){
   env->GetByteArrayRegion(bytes,k*size,size,raw.data());
   if(env->ExceptionCheck())return nullptr;
   for(int i=0;i<size;i++)f[i]=static_cast<uint8_t>(raw[i])/255.f;
   c.add(f,w,h);
  }
  auto out=c.finish();auto dst=env->NewFloatArray(out.size());
  if(dst)env->SetFloatArrayRegion(dst,0,out.size(),out.data());
  return dst;
 }catch(...){return nullptr;}
}
