from pathlib import Path
import subprocess,os,shutil
root=Path(__file__).resolve().parents[1]
research=root/'research/episode-adaptive'
stage=root/'android/app/src/main/java/com/example/liteplayer'
def once(s,a,b):
    assert s.count(a)==1,(a,s.count(a))
    return s.replace(a,b,1)
# New app-private native lib; no changes to shipped timing library.
ndk=Path(os.environ['ANDROID_HOME'])/'ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android23-clang++'
assert ndk.is_file()
out=root/'android/app/src/main/jniLibs/arm64-v8a/libepisode_adaptive.so'
subprocess.run([str(ndk),'-shared','-fPIC','-O3','-std=c++17','-static-libstdc++','-Wl,-z,max-page-size=16384','-Wl,-z,common-page-size=16384','-I',str(research),str(research/'integration/episode_jni.cpp'),'-o',str(out)],check=True)
shutil.copyfile(research/'integration/EpisodeAdaptive.kt',stage/'EpisodeAdaptive.kt')
gpu=(research/'integration/EpisodeAdaptiveGpu.kt').read_text()
constants=[]
for name,file in [('BLUR','route_tensor.frag'),('TENSOR','tensor.frag'),('ROUTE','route.frag'),('MRT','phase_mrt.frag')]:
    constants.append('private const val '+name+'="""'+(research/'gpu'/file).read_text()+'"""')
gpu=once(gpu,'// SHADER_CONSTANTS','\n        '.join(constants))
(stage/'EpisodeAdaptiveGpu.kt').write_text(gpu)
p=stage/'Temporal720.kt';s=p.read_text()
s=once(s,'    private val bbcLut=BbcLut()','    private val adaptiveGpu=EpisodeAdaptiveGpu()\n    private val bbcLut=BbcLut()')
s=once(s,'G.glUniformMatrix4fv(matrixLocation,1,false,matrix,0);draw()','G.glUniformMatrix4fv(matrixLocation,1,false,matrix,0);draw()\n            adaptiveGpu.prepare(current.tex)')
s=once(s,'uniform sampler2D image;','uniform sampler2D image;\n        uniform float adaptiveActive;\n        uniform highp sampler2D adaptiveRow0,adaptiveRow1,adaptiveRow2;')
s=once(s,'vec3 rgb=texture(image,uv).rgb;','''vec3 rgb=texture(image,uv).rgb;
            if(adaptiveActive>.5){
                ivec2 q=clamp(ivec2(uv*vec2(3840.,2160.)),ivec2(0),ivec2(3839,2159));
                q.y=2159-q.y;
                ivec2 p=q/3,phase=q-p*3;
                vec4 a=texelFetch(adaptiveRow0,p,0),b=texelFetch(adaptiveRow1,p,0),c=texelFetch(adaptiveRow2,p,0);
                float residual=phase.y==0?a[phase.x]:phase.y==1?b[phase.x]:c[phase.x];
                // Conservative additional spatial residual on original reconstruction, before HDR.
                rgb=clamp(rgb+vec3(clamp(.65*residual,-.025,.025)),0.,1.);
            }''')
s=once(s,'G.glUniform1f(shiningLocation,if(ShiningPresentation.enhanced)1f else 0f)','G.glUniform1f(shiningLocation,if(ShiningPresentation.enhanced)1f else 0f)\n        adaptiveGpu.bind(present)')
s=once(s,'fun close(){bbcLut.close();','fun close(){adaptiveGpu.close();bbcLut.close();')
p.write_text(s)
p=root/'android/app/src/main/kotlin/com/edde746/plezy/exoplayer/ExoPlayerCore.kt';s=p.read_text()
s=once(s,'import com.example.liteplayer.ReferenceScalerView','import com.example.liteplayer.ReferenceScalerView\nimport com.example.liteplayer.EpisodeAdaptive')
s=once(s,'    currentMediaUri = uri\n    currentHeaders = headers','    EpisodeAdaptive.reset()\n    currentMediaUri = uri\n    currentHeaders = headers')
s=once(s,'    if (!shiningReusePending && !shiningEligible(currentVideoFormat) && shiningView != null) detachShining()','''    if (!shiningReusePending && !shiningEligible(currentVideoFormat) && shiningView != null) detachShining()
    val adaptiveFormat=currentVideoFormat
    if(shiningEligible(adaptiveFormat) && adaptiveFormat?.width==1280 && adaptiveFormat.height==720) {
      currentMediaUri?.let { EpisodeAdaptive.request(activity,it,currentHeaders) }
    }''')
p.write_text(s)
print("Experimental 720p residual integration staged; original HDR curve, AFR, audio and native UHD paths unchanged.")
