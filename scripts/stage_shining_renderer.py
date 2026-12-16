"""Reconstruct renderer from the exact installed, verified Shining V10 Precision commit.
Execute the pinned source-generation steps only; never publish or build its standalone APK.
"""
from pathlib import Path
import subprocess, shutil, re, hashlib

ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "shining-source"
SHA = "ee34e2e963773ca3408dad198279365f968fd69b"
assert subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=SRC, text=True).strip() == SHA
wf = (SRC / ".github/workflows/reflite-dlna.yml").read_text().splitlines()
steps = []
for i, line in enumerate(wf):
    if line.startswith("      - name: "):
        name = line.split("name: ",1)[1]
        if name == "Build Reflite APK":
            break
        end = i+1
        while end < len(wf) and not wf[end].startswith("      - ") and not re.match(r"^  \\w", wf[end]):
            end += 1
        block = wf[i+1:end]
        for j, row in enumerate(block):
            if row.startswith("        run: "):
                command = row[len("        run: "):]
                if command == "|":
                    command = "\n".join(x[10:] if x.startswith("          ") else x for x in block[j+1:])
                steps.append((name, command))
                break
assert len(steps) > 55, len(steps)
assert steps[0][0] == "Unpack stable Android project"
aligned = set()
for name, command in steps:
    # Only relink the two original arm64 Shining libraries. Same pinned
    # compiler, source, optimization, dependencies, and JNI symbols.
    for source, library in (("/tmp/reflite_timing.c", "libreflite_timing.so"),
                            ("/tmp/shining_gpu.c", "libshining_gpu.so")):
        original = 'aarch64-linux-android23-clang" -shared -fPIC -O2 ' + source
        if original in command:
            assert command.count(original) == 1
            command = command.replace(original, original + " -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384", 1)
            aligned.add(library)
    print("Shining source step:", name, flush=True)
    subprocess.run(["bash", "-euo", "pipefail", "-c", command], cwd=SRC, check=True)
assert aligned == {"libreflite_timing.so", "libshining_gpu.so"}, aligned
proj = SRC / "proj/app/src/main"
src = proj / "java/com/example/liteplayer"
dst = ROOT / "android/app/src/main"
files = ["ReferenceScalerView.kt","Temporal720.kt","Temporal1080.kt","FsrcnnxPipeline.kt","ShiningPresentation.kt","BbcLut.kt","HighlightProbe.kt"]
out = dst / "java/com/example/liteplayer"
out.mkdir(parents=True, exist_ok=True)
for name in files:
    p = src / name
    assert p.is_file(), name
    data = p.read_bytes()
    print(name, hashlib.sha256(data).hexdigest(), flush=True)
    shutil.copyfile(p, out / name)
# JNI symbol names rely on the original class package. Keep that name intact
# through R8. This annotation does not change the rendering math.
p = out / "ReferenceScalerView.kt"
s = p.read_text()
assert s.count("class ReferenceScalerView(") == 1
p.write_text(s.replace("class ReferenceScalerView(", "@androidx.annotation.Keep\nclass ReferenceScalerView(", 1))
# Preserve the EGL context across compatible episodes, but clear temporal history.
s = p.read_text()
anchor = "    fun resetDisplayTiming() {"
assert s.count(anchor) == 1
s = s.replace(anchor, """    fun resetForNewMedia() {
        resetDisplayTiming()
        queueEvent {
            temporal720?.invalidate()
            temporal1080?.invalidate()
        }
    }

""" + anchor, 1)
p.write_text(s)

s = p.read_text()
# Prime the HDR EGL surface before the first decoded frame, so a cold
# HDMI switch can settle before the visible picture starts.
old = "if (!hasVideoFrame) return"
assert s.count(old) == 1
s = s.replace(old, """if (!hasVideoFrame) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }""", 1)
# Keep HDR initialization diagnostics in logcat rather than on screen.
old = "post { android.widget.Toast.makeText(context,msg,android.widget.Toast.LENGTH_LONG).show() }"
assert s.count(old) == 1
s = s.replace(old, 'android.util.Log.i("ShiningHDR", msg)', 1)
# All inherited renderer diagnostic toasts are log-only in Reflite.
# Match the generated Kotlin calls, leaving activation and fallback logic intact.
toast = re.compile(r'post\s*\{\s*android\.widget\.Toast\.makeText\(context,\s*(.*?),\s*android\.widget\.Toast\.LENGTH_(?:SHORT|LONG)\)\.show\(\)\s*\}')
assert 'Temporal 720p active' in s
s, count = toast.subn(lambda m: 'android.util.Log.i("Shining", ' + m.group(1) + ')', s)
assert count >= 1 and 'Toast.makeText' not in s, count
print("Renderer diagnostic toasts redirected:", count, flush=True)
p.write_text(s)

for name in ("reflite", "bbc-luts"):
    shutil.copytree(proj / "assets" / name, dst / "assets" / name, dirs_exist_ok=True)
jni = dst / "jniLibs/arm64-v8a"
jni.mkdir(parents=True, exist_ok=True)
for name in ("libreflite_timing.so", "libshining_gpu.so"):
    shutil.copyfile(proj / "jniLibs/arm64-v8a" / name, jni / name)
# Verify ELF PT_LOAD headers, not just the APK ZIP entry positions.
import struct
for name in sorted(aligned):
    data = (jni / name).read_bytes()
    assert data[:6] == b"\x7fELF\x02\x01", name
    phoff = struct.unpack_from("<Q", data, 32)[0]
    entsize, count = struct.unpack_from("<HH", data, 54)
    assert entsize >= 56
    loads = []
    for i in range(count):
        kind, flags, off, addr, phys, filesz, memsz, align = struct.unpack_from("<IIQQQQQQ", data, phoff + i * entsize)
        if kind == 1:
            assert align >= 16384 and (addr - off) % 16384 == 0, (name, hex(align), off, addr)
            loads.append(hex(align))
    assert loads, name
    print(name, "PT_LOAD alignments:", ", ".join(loads))
print("Pinned Shining renderer staged:", SHA)


# Remaestro: separate reconstruction program, compiled only when selected.
# The B54 shader and all original profiles are left intact.
def rm_once(text, old, new):
    assert text.count(old) == 1, (old, text.count(old))
    return text.replace(old, new, 1)

p = out / "ShiningPresentation.kt"
s = p.read_text()
s = rm_once(s, "@Volatile var specular: Boolean = false",
    "@Volatile var specular: Boolean = false\n    @Volatile var remaestro: Boolean = false")
p.write_text(s)

p = out / "Temporal720.kt"
s = p.read_text()
anchor = '    private val shiningDetailLocation=G.glGetUniformLocation(reconstruct,"detailExtra")'
addition = '''    private var remaestroProgram = 0
    private var remaestroFailed = false
    private var remaestroReadyLocation = -1
    private var remaestroDetailLocation = -1
    private var lastRemaestro = false

    private fun getRemaestroProgram(): Int {
        if (remaestroFailed) return 0
        if (remaestroProgram != 0) return remaestroProgram
        return try {
            val id = program("""#version 300 es
        precision highp float;in vec2 uv;out vec4 color;
        uniform sampler2D cur,old,flow,history;uniform float ready;uniform float detailExtra;
        const vec2 pt=vec2(1./1280.,1./720.);
        float y(vec3 c){return dot(c,vec3(.2126,.7152,.0722));}
void taps(float f,out float w[5],out float cc){
 vec4 a=vec4(.03121603,-.14646632,-.09373845,.01271681);
 if(f>.5)a=a.wzyx;
 if(f<.1||f>.9)a=vec4(0.);
 w[0]=a.x;w[1]=a.y;w[2]=1.-dot(a,vec4(1.));w[3]=a.z;w[4]=a.w;
 cc=f<.1?0.:f>.9?1.:f>.5?.68033:.31967;
}
vec3 fine(){
 vec2 pos=uv/pt-.5;
 float h[5],v[5],x,z;
 taps(fract(pos.x),h,x);taps(fract(pos.y),v,z);
 vec3 s=vec3(0.),mid=s;
 for(int j=0;j<5;j++)for(int i=0;i<5;i++){
 vec2 o=vec2(i==2?x:float(i<2?i-2:i-1),j==2?z:float(j<2?j-2:j-1));
 vec3 c=texture(cur,(floor(pos)+.5+o)*pt).rgb;
 if(i==2&&j==2)mid=c;
 s+=c*h[i]*v[j];
 }
 vec3 d=s-mid;
 return s+clamp(d*.18,-.014,.014)*smoothstep(.005,.045,abs(y(d)));
}
float K(float x,float z){return y(texture(cur,uv+vec2(x,z)*pt).rgb);}
void main(){
 vec3 c=texture(cur,uv).rgb;
 float lu=y(c);
 bool F=detailExtra>.5&&textureSize(history,0).x==3840;
 vec3 a=c;
 float L=lu,H=lu;
 if(F)a=fine();else{
 float l=K(-1.,0.),r=K(1.,0.),b=K(0.,-1.),t=K(0.,1.);
 L=min(L,min(min(l,r),min(b,t)));H=max(H,max(max(l,r),max(b,t)));
 float d=K(-1.,-1.)+K(1.,-1.)+K(-1.,1.)+K(1.,1.);
 a+=vec3(clamp(lu+1.105*(20.*lu-4.*(l+r+b+t)-d)/24.,L-.036,H+.036)-lu);
 }
 float res=y(a);
 if(ready>.5){
 vec3 m=texture(flow,uv).rgb;
 vec2 q=uv+m.xy*pt;
 float pr=y(texture(history,q).rgb);
 float ob=y(texture(old,q).rgb);
 float tr=m.z*(1.-smoothstep(.016,.070,abs(ob-lu)))*smoothstep(.04,.32,length(fract(m.xy+.5)-.5));
 if(any(lessThan(q,pt))||any(greaterThan(q,1.-pt)))tr=0.;
 if(!F){
 vec2 e=(floor(q/pt)+.5)*pt;
 res=clamp(mix(res,clamp(pr,L-.036,H+.036),.52*tr)+tr*(1.-smoothstep(.10,.70,length((q-e)/pt)))*.82*(y(texture(old,e).rgb)-ob),L-.045,H+.045);
 }else res+=clamp(pr-res,-.035,.035)*tr*.32;
 }
 color=vec4(clamp(a+vec3(res-y(a)),0.,1.),1.);
}
            """)
            G.glUseProgram(id)
            for ((unit, name) in arrayOf("cur", "old", "flow", "history").withIndex()) {
                G.glUniform1i(G.glGetUniformLocation(id, name), unit)
            }
            remaestroReadyLocation = G.glGetUniformLocation(id, "ready")
            remaestroDetailLocation = G.glGetUniformLocation(id, "detailExtra")
            check(remaestroReadyLocation >= 0 && remaestroDetailLocation >= 0)
            remaestroProgram = id
            android.util.Log.i("Shining", "Remaestro 720p reconstruction compiled")
            id
        } catch (e: Exception) {
            remaestroFailed = true
            android.util.Log.w("Shining", "Remaestro unavailable; original renderer retained", e)
            0
        }
    }

'''
s = rm_once(s, anchor, addition + anchor)
s = rm_once(s, "        ensure(w,h)",
    """        ensure(w,h)
        val rm = if (ShiningPresentation.remaestro) getRemaestroProgram() else 0
        val useRemaestro = rm != 0
        if (useRemaestro != lastRemaestro) {
            valid = false
            lastRemaestro = useRemaestro
        }""")
s = rm_once(s, "begin(reconstruct,out)", "begin(if (useRemaestro) rm else reconstruct,out)")
s = rm_once(s, "G.glUniform1f(shiningDetailLocation,0f);draw()",
    """if (useRemaestro) {
                G.glUniform1f(remaestroReadyLocation, if (ready) 1f else 0f)
                G.glUniform1f(remaestroDetailLocation, 1f)
            } else {
                G.glUniform1f(shiningDetailLocation,0f)
            }
            draw()""")
# Uniform 'ready' belongs to the active reconstruction program, so do not
# upload the original program's location into the Remaestro program.
s = rm_once(s, "G.glUniform1f(readyLocation,if(ready)1f else 0f);if (useRemaestro)",
    "if (!useRemaestro) G.glUniform1f(readyLocation,if(ready)1f else 0f)\n            if (useRemaestro)")
s = rm_once(s, 'ShiningPresentation.confirm(profileEpoch,present,"enhanced","Temporal720",hdrOutput)',
    'ShiningPresentation.confirm(profileEpoch,present,"enhanced",if (useRemaestro) "Temporal720 Remaestro" else "Temporal720",hdrOutput)')
p.write_text(s)
print("Remaestro 720p reconstruction separately staged; original shader preserved")
