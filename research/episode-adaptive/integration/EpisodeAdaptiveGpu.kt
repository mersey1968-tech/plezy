package com.example.liteplayer

import android.opengl.GLES30 as G
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Single-frame residual pass only. No playback clock, surface or audio changes. */
internal class EpisodeAdaptiveGpu {
    private val w=1280
    private val h=720
    private var failed=false
    private var prepared: FloatArray?=null
    private var uploaded: FloatArray?=null
    private var fbo=0
    private var weights=0
    private var textures=IntArray(0)
    private val programs=HashMap<String,Int>()
    private val vertex="""#version 300 es
        void main(){vec2 p=vec2(float(gl_VertexID&1),float(gl_VertexID>>1));gl_Position=vec4(p*2.-1.,0.,1.);}
    """
    private fun program(key:String,fragment:String):Int=programs.getOrPut(key) {
        fun compile(type:Int,source:String):Int {
            val s=G.glCreateShader(type);G.glShaderSource(s,source);G.glCompileShader(s)
            val ok=IntArray(1);G.glGetShaderiv(s,G.GL_COMPILE_STATUS,ok,0)
            if(ok[0]!=1){G.glDeleteShader(s);error("Adaptive shader compile")}
            return s
        }
        val v=compile(G.GL_VERTEX_SHADER,vertex)
        val f=try { compile(G.GL_FRAGMENT_SHADER,fragment) } catch(t:Throwable){G.glDeleteShader(v);throw t}
        val p=G.glCreateProgram()
        G.glAttachShader(p,v);G.glAttachShader(p,f);G.glLinkProgram(p);G.glDeleteShader(v);G.glDeleteShader(f)
        val ok=IntArray(1);G.glGetProgramiv(p,G.GL_LINK_STATUS,ok,0)
        if(ok[0]!=1){G.glDeleteProgram(p);error("Adaptive shader link")}
        p
    }
    private fun texture(width:Int,height:Int,format:Int):Int {
        val names=IntArray(1);G.glGenTextures(1,names,0);val id=names[0]
        G.glBindTexture(G.GL_TEXTURE_2D,id)
        G.glTexParameteri(G.GL_TEXTURE_2D,G.GL_TEXTURE_MIN_FILTER,G.GL_NEAREST)
        G.glTexParameteri(G.GL_TEXTURE_2D,G.GL_TEXTURE_MAG_FILTER,G.GL_NEAREST)
        G.glTexParameteri(G.GL_TEXTURE_2D,G.GL_TEXTURE_WRAP_S,G.GL_CLAMP_TO_EDGE)
        G.glTexParameteri(G.GL_TEXTURE_2D,G.GL_TEXTURE_WRAP_T,G.GL_CLAMP_TO_EDGE)
        G.glTexImage2D(G.GL_TEXTURE_2D,0,format,width,height,0,G.GL_RGBA,G.GL_FLOAT,null)
        return id
    }
    private fun ensure(){
        if(fbo!=0)return
        val a=IntArray(1);G.glGenFramebuffers(1,a,0);fbo=a[0]
        // capture luma + two reusable tensor textures + three phase rows.
        textures=IntArray(6)
        for(i in textures.indices)textures[i]=texture(w,h,G.GL_RGBA16F)
        weights=texture(3,225,G.GL_RGBA32F)
    }
    private fun upload(bank:FloatArray){
        val b=ByteBuffer.allocateDirect(225*3*4*4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for(i in 0 until 225)for(row in 0..2) {
            for(x in 0..2)b.put(bank[i*9+row*3+x])
            b.put(0f)
        }
        b.flip()
        G.glBindTexture(G.GL_TEXTURE_2D,weights)
        G.glTexSubImage2D(G.GL_TEXTURE_2D,0,0,0,3,225,G.GL_RGBA,G.GL_FLOAT,b)
        uploaded=bank
    }
    private fun pass(p:Int,dst:IntArray,src:Array<Pair<String,Int>>,axis:Int=-1,stage:Int=-1){
        G.glBindFramebuffer(G.GL_FRAMEBUFFER,fbo)
        for(i in 0..2)G.glFramebufferTexture2D(G.GL_FRAMEBUFFER,G.GL_COLOR_ATTACHMENT0+i,G.GL_TEXTURE_2D,if(i<dst.size)dst[i] else 0,0)
        val buffers=IntArray(dst.size){G.GL_COLOR_ATTACHMENT0+it}
        G.glDrawBuffers(buffers.size,buffers,0)
        check(G.glCheckFramebufferStatus(G.GL_FRAMEBUFFER)==G.GL_FRAMEBUFFER_COMPLETE)
        G.glViewport(0,0,w,h);G.glUseProgram(p)
        src.forEachIndexed { i,(name,tex) ->
            G.glActiveTexture(G.GL_TEXTURE0+i);G.glBindTexture(G.GL_TEXTURE_2D,tex)
            G.glUniform1i(G.glGetUniformLocation(p,name),i)
        }
        if(axis>=0)G.glUniform1i(G.glGetUniformLocation(p,"axis"),axis)
        if(stage>=0)G.glUniform1i(G.glGetUniformLocation(p,"stage"),stage)
        G.glDrawArrays(G.GL_TRIANGLE_STRIP,0,4)
    }
    fun prepare(source:Int) {
        prepared=null
        val bank=EpisodeAdaptive.bank ?: return
        if(failed)return
        try {
            ensure();if(uploaded!==bank)upload(bank)
            val luma=program("luma",LUMA)
            val blur=program("blur",BLUR)
            val tensor=program("tensor",TENSOR)
            val route=program("route",ROUTE)
            val mrt=program("mrt",MRT)
            val a=textures[0];val b=textures[1];val c=textures[2]
            pass(luma,intArrayOf(a),arrayOf("image" to source))
            pass(blur,intArrayOf(b),arrayOf("image" to a),0,0)
            pass(blur,intArrayOf(c),arrayOf("image" to b),1,0)
            pass(tensor,intArrayOf(b),arrayOf("image" to c))
            pass(blur,intArrayOf(c),arrayOf("image" to b),0,1)
            pass(blur,intArrayOf(b),arrayOf("image" to c),1,1)
            pass(route,intArrayOf(c),arrayOf("image" to b))
            pass(mrt,intArrayOf(textures[3],textures[4],textures[5]),arrayOf("sourceLuma" to a,"routing" to c,"packedWeights" to weights))
            check(G.glGetError()==G.GL_NO_ERROR)
            prepared=bank
        } catch(_:Throwable) {
            failed=true;prepared=null;close()
            repeat(8){G.glGetError()}
            Log.w("EpisodeAdaptive","GPU path unavailable; original renderer retained")
        }
    }
    fun bind(p:Int) {
        val enabled=prepared!=null && prepared===EpisodeAdaptive.bank && !failed
        G.glUniform1f(G.glGetUniformLocation(p,"adaptiveActive"),if(enabled)1f else 0f)
        for(i in 0..2){
            G.glUniform1i(G.glGetUniformLocation(p,"adaptiveRow"+i),1+i)
            if(enabled){G.glActiveTexture(G.GL_TEXTURE0+1+i);G.glBindTexture(G.GL_TEXTURE_2D,textures[3+i])}
        }
        G.glActiveTexture(G.GL_TEXTURE0)
    }
    fun close(){
        prepared=null;uploaded=null
        if(textures.isNotEmpty())G.glDeleteTextures(textures.size,textures,0)
        textures=IntArray(0)
        if(weights!=0)G.glDeleteTextures(1,intArrayOf(weights),0);weights=0
        if(fbo!=0)G.glDeleteFramebuffers(1,intArrayOf(fbo),0);fbo=0
        programs.values.forEach{G.glDeleteProgram(it)};programs.clear()
    }
    companion object {
        private const val LUMA="""#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D image;
out vec4 color;
void main(){float y=dot(texelFetch(image,ivec2(int(gl_FragCoord.x),719-int(gl_FragCoord.y)),0).rgb,vec3(.2126,.7152,.0722));color=vec4(y,0.,0.,1.);}
"""
        // SHADER_CONSTANTS
    }
}
