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

# Source-only film cadence probe. Retain existing EGL scheduling and shader
# code unchanged; report measured EGL display-present intervals at ns precision.
s = p.read_text()
old = "private var lastPresented = 0L"
assert s.count(old) == 1
s = s.replace(old, old + """
    @Volatile private var filmPresentReferenceNs = 0L
    private var filmPresentSeenReferenceNs = 0L
    fun configureFilmPresentationProbe(referenceNs: Long) {
        filmPresentReferenceNs = referenceNs
    }
    private var filmPresentSamples = 0L
    private var filmPresentSumNs = 0L
    private var filmPresentMinNs = Long.MAX_VALUE
    private var filmPresentMaxNs = 0L
    private var filmPresentOutliers = 0L
    private var filmPresentDiscontinuities = 0L
    @Volatile private var filmPresentSummary = "No valid EGL present timestamps"
    fun filmPresentationReport() = filmPresentSummary
    private fun recordFilmPresentInterval(dt: Long) {
        val referenceNs = filmPresentReferenceNs
        if (referenceNs != filmPresentSeenReferenceNs) {
            filmPresentSeenReferenceNs = referenceNs
            resetFilmPresentationReport()
            return
        }
        if (referenceNs <= 0L) return
        // EGL buffer presentations, not necessarily unique decoded frames.
        if (dt <= 0L || dt > 250000000L) {
            filmPresentDiscontinuities++
            return
        }
        filmPresentSamples++
        filmPresentSumNs += dt
        filmPresentMinNs = minOf(filmPresentMinNs, dt)
        filmPresentMaxNs = maxOf(filmPresentMaxNs, dt)
        val toleranceNs = (referenceNs * 12L / 100L).coerceAtLeast(2_000_000L)
        if (kotlin.math.abs(dt-referenceNs)>toleranceNs) filmPresentOutliers++
        if (filmPresentSamples == 24L || filmPresentSamples % 120L == 0L) {
            filmPresentSummary = "reference ns=$referenceNs EGL presents=$filmPresentSamples mean ns=${filmPresentSumNs.toDouble()/filmPresentSamples}" +
                " min=$filmPresentMinNs max=$filmPresentMaxNs outliers=$filmPresentOutliers discontinuities=$filmPresentDiscontinuities"
        }
    }
    private fun resetFilmPresentationReport() {
        filmPresentSamples=0L; filmPresentSumNs=0L
        filmPresentMinNs=Long.MAX_VALUE; filmPresentMaxNs=0L
        filmPresentOutliers=0L; filmPresentDiscontinuities=0L
        filmPresentSummary="No valid EGL present timestamps"
    }
""", 1)
old = "val dt = t-lastPresented"
assert s.count(old) == 1
s = s.replace(old, old + "\n                    recordFilmPresentInterval(dt)", 1)
old = "            temporal720?.invalidate()"
assert s.count(old) >= 1
# Reset the extra diagnostic counters (not the renderer timing state) on
# confirmed compatible-item handoff, on the thread that owns the counters.
anchor = """    fun resetForNewMedia() {
        resetDisplayTiming()
        queueEvent {
"""
assert s.count(anchor) == 1
s = s.replace(anchor, anchor + "            resetFilmPresentationReport()\n", 1)
p.write_text(s)

# 25.000 fps / 50 Hz: use the measured vsync midpoint, not the previous
# slowly-corrected phase. Preserve every other scheduler branch and gate.
s = p.read_text()
old = """        var target=gridTarget+period*2
        if (gridTarget==0L || target<now+period/4 || target>now+period*4) {
            target=earliest
            gridResets++
        } else {
            val phase=(target-anchor+period/2)%period
            val error=if (phase>period/2) phase-period else phase
            target-=error.coerceIn(-250000L,250000L)
        }"""
assert s.count(old) == 1, "Pinned 720p/50Hz midpoint scheduler changed"
new = """        var target=gridTarget+period*2
        if (filmPresentReferenceNs == 40000000L && gridTarget != 0L) {
            // Snap to the nearest midpoint of the measured 50Hz grid.
            // Validate after phase adjustment, so we never ask EGL to
            // present a frame on a midpoint whose lead time has expired.
            val phase=Math.floorMod(target-anchor+period/2,period)
            val error=if (phase>period/2) phase-period else phase
            target-=error
            if (target<now+period/4 || target>now+period*4) {
                target=earliest
                gridResets++
            }
        } else if (gridTarget==0L || target<now+period/4 || target>now+period*4) {
            target=earliest
            gridResets++
        } else {
            val phase=(target-anchor+period/2)%period
            val error=if (phase>period/2) phase-period else phase
            target-=error.coerceIn(-250000L,250000L)
        }"""
s = s.replace(old, new, 1)
old = "    fun filmPresentationReport() = filmPresentSummary"
assert s.count(old) == 1
s = s.replace(old, old + '\n    fun midpointReport() = "Midpoint requests=$gridFrames resets=$gridResets"', 1)
p.write_text(s)

# 25fps-only extra display-refresh lead, plus a non-allocating frame-ID trace.
# This is a separate reversible experiment; shader code and native 4K untouched.
s = p.read_text()
old = "val earliest=anchor+((now-anchor+period*2+period-1)/period)*period-period/2"
assert s.count(old) == 1
s = s.replace(old, old + " + (if (filmPresentReferenceNs == 40000000L) period else 0L)", 1)
old = "            if (target<now+period/4 || target>now+period*4) {"
assert s.count(old) == 1
s = s.replace(old, "            if (target<now+period/4 || target>now+period*5) {", 1)
old = "    fun midpointReport() = " + '"Midpoint requests=$gridFrames resets=$gridResets"'
assert s.count(old) == 1
s = s.replace(old, """    private var gridMeasurementTarget = 0L
    private val gridTraceIds = LongArray(64) { -1L }
    private val gridTraceTargets = LongArray(64)
    private var previousMeasuredGridTarget = 0L
    @Volatile private var gridMinSubmitLeadNs = Long.MAX_VALUE
    @Volatile private var gridActualOutliers = 0L
    @Volatile private var gridOtherOutliers = 0L
    fun midpointReport(): String {
        val lead = gridMinSubmitLeadNs
        return "Midpoint requests=$gridFrames resets=$gridResets lead min=" +
            (if (lead == Long.MAX_VALUE) "n/a" else (lead / 100000L / 10.0).toString() + "ms") +
            "\\nEGL outliers: on-grid=$gridActualOutliers other=$gridOtherOutliers"
    }
    private fun traceGridFrame(id: Long) {
        if (filmPresentReferenceNs != 40000000L) return
        val slot = (id and 63L).toInt()
        gridTraceIds[slot] = id
        gridTraceTargets[slot] = gridMeasurementTarget
        if (gridMeasurementTarget > 0L) {
            gridMinSubmitLeadNs = minOf(gridMinSubmitLeadNs, gridMeasurementTarget-System.nanoTime())
        }
    }
    private fun traceGridPresent(id: Long, actual: Long, previousActual: Long) {
        if (filmPresentReferenceNs != 40000000L) return
        val slot = (id and 63L).toInt()
        val target = if (gridTraceIds[slot] == id) gridTraceTargets[slot] else 0L
        if (actual > 0L && previousActual > 0L) {
            val dt = actual-previousActual
            if (dt in 1L..250000000L && kotlin.math.abs(dt-40000000L)>4800000L) {
                if (target > 0L && previousMeasuredGridTarget > 0L &&
                    kotlin.math.abs(target-previousMeasuredGridTarget-40000000L)<=4800000L) {
                    gridActualOutliers++
                } else gridOtherOutliers++
            }
        }
        previousMeasuredGridTarget = if (actual > 0L) target else 0L
    }
""", 1)
old = "        gridFresh=false"
assert s.count(old) == 1
s = s.replace(old, old + "\n        gridMeasurementTarget=0L", 1)
old = "android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_DRAW),target)) gridFrames++"
assert s.count(old) == 1
s = s.replace(old, """android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_DRAW),target)) {
            gridFrames++
            if (filmPresentReferenceNs == 40000000L) gridMeasurementTarget=target
        }""", 1)
old = "val t = actualTime(frameIds.peekFirst())"
assert s.count(old) == 1
s = s.replace(old, "val measuredId = frameIds.peekFirst()\n            val t = actualTime(measuredId)", 1)
old = "frameIds.removeFirst()"
assert s.count(old) == 1
s = s.replace(old, old + "\n            traceGridPresent(measuredId, t, lastPresented)", 1)
old = "if (id>=0L) frameIds.addLast(id)"
assert s.count(old) == 1
s = s.replace(old, "if (id>=0L) { traceGridFrame(id); frameIds.addLast(id) }", 1)
old = '        filmPresentSummary="No valid EGL present timestamps"'
assert s.count(old) == 1
s = s.replace(old, old + """
        gridTraceIds.fill(-1L)
        gridTraceTargets.fill(0L)
        previousMeasuredGridTarget=0L
        gridMinSubmitLeadNs=Long.MAX_VALUE
        gridActualOutliers=0L
        gridOtherOutliers=0L""", 1)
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
