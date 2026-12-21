import os,ctypes as C,time, pathlib,numpy as np
os.environ['EGL_PLATFORM']='surfaceless'
E=C.CDLL('libEGL.so.1');G=C.CDLL('libGLESv2.so.2')
CI=C.c_int;CU=C.c_uint;CF=C.c_float;CP=C.c_void_p;CS=C.c_char_p
def bind(lib,name,ret,*args):
 f=getattr(lib,name);f.restype=ret;f.argtypes=args;return f
display=bind(E,'eglGetDisplay',CP,CP)(None)
assert display
major=CI();minor=CI();assert bind(E,'eglInitialize',CU,CP,CP,CP)(display,C.byref(major),C.byref(minor))
assert bind(E,'eglBindAPI',CU,CU)(0x30A0)
cfg=CP();n=CI();attrs=(CI*11)(0x3033,1,0x3040,0x40,0x3024,8,0x3023,8,0x3022,8,0x3038)
assert bind(E,'eglChooseConfig',CU,CP,CP,CP,CI,CP)(display,attrs,C.byref(cfg),1,C.byref(n)) and n.value
surface=bind(E,'eglCreatePbufferSurface',CP,CP,CP,CP)(display,cfg,(CI*5)(0x3057,1,0x3056,1,0x3038))
ctx=bind(E,'eglCreateContext',CP,CP,CP,CP,CP)(display,cfg,None,(CI*3)(0x3098,3,0x3038))
assert ctx and surface and bind(E,'eglMakeCurrent',CU,CP,CP,CP,CP)(display,surface,surface,ctx)
def gl(name,ret,*args):return bind(G,'gl'+name,ret,*args)
print('GPU',gl('GetString',CS,CU)(0x1F01).decode(),flush=True)
shader=gl('CreateShader',CU,CU);shaderSource=gl('ShaderSource',None,CU,CI,CP,CP);compile=gl('CompileShader',None,CU);status=gl('GetShaderiv',None,CU,CU,CP);log=gl('GetShaderInfoLog',None,CU,CI,CP,CP)
def sh(typ,src):
 k=shader(typ);s=C.c_char_p(src.encode());shaderSource(k,1,C.byref(s),None);compile(k);ok=CI();status(k,0x8B81,C.byref(ok))
 if not ok.value:
  b=C.create_string_buffer(8192);log(k,8192,None,b);raise RuntimeError(b.value.decode())
 return k
vertex=sh(0x8B31,'#version 300 es\nvoid main(){vec2 p=vec2(float(gl_VertexID&1),float(gl_VertexID>>1));gl_Position=vec4(p*2.-1.,0.,1.);}')
def program(path):
 p=gl('CreateProgram',CU)();attach=gl('AttachShader',None,CU,CU);attach(p,vertex);attach(p,sh(0x8B30,path.read_text()));gl('LinkProgram',None,CU)(p);ok=CI();gl('GetProgramiv',None,CU,CU,CP)(p,0x8B82,C.byref(ok));assert ok.value,path
 return p
folder=pathlib.Path(__file__).parent
programs={p.stem:program(p) for p in folder.glob('*.frag')}
allocated=[]
def texture(a,w,h):
 t=CU();gl('GenTextures',None,CI,CP)(1,C.byref(t));gl('BindTexture',None,CU,CU)(0x0DE1,t)
 for p,v in [(0x2801,0x2600),(0x2800,0x2600),(0x2802,0x812F),(0x2803,0x812F)]:gl('TexParameteri',None,CU,CU,CI)(0x0DE1,p,v)
 gl('TexImage2D',None,CU,CI,CI,CI,CI,CI,CU,CU,CP)(0x0DE1,0,0x8814,w,h,0,0x1908,0x1406,None if a is None else a.ctypes.data)
 allocated.append(t.value)
 return t.value
def fromarray(a):
 h,w=a.shape[:2];out=np.zeros((h,w,4),np.float32);out[...,3]=1
 if a.ndim==2:out[...,0]=a
 else:out[...,:a.shape[2]]=a
 return texture(out,w,h)
fbo=CU();gl('GenFramebuffers',None,CI,CP)(1,C.byref(fbo))
gl('BindFramebuffer',None,CU,CU)(0x8D40,fbo)
def run(name,w,h,inputs,ints={},n=1):
 targets=[texture(None,w,h) for _ in range(n)]
 for j in range(3):
  gl('FramebufferTexture2D',None,CU,CU,CU,CU,CI)(0x8D40,0x8CE0+j,0x0DE1,targets[j] if j<n else 0,0)
 gl('DrawBuffers',None,CI,CP)(n,(CU*n)(*[0x8CE0+j for j in range(n)]))
 assert gl('CheckFramebufferStatus',CU,CU)(0x8D40)==0x8CD5
 p=programs[name];gl('UseProgram',None,CU)(p);gl('Viewport',None,CI,CI,CI,CI)(0,0,w,h)
 loc=gl('GetUniformLocation',CI,CU,CS);seti=gl('Uniform1i',None,CI,CI)
 for k,(n,t) in enumerate(inputs.items()):
  gl('ActiveTexture',None,CU)(0x84C0+k);gl('BindTexture',None,CU,CU)(0x0DE1,t);seti(loc(p,n.encode()),k)
 for n,v in ints.items():seti(loc(p,n.encode()),v)
 gl('DrawArrays',None,CU,CI,CI)(5,0,4)
 err=gl('GetError',CU)();assert err==0,hex(err)
 return targets if len(targets)>1 else targets[0]
def read(t,w,h):
 gl('FramebufferTexture2D',None,CU,CU,CU,CU,CI)(0x8D40,0x8CE0,0x0DE1,t,0);a=np.empty((h,w,4),np.float32);gl('ReadPixels',None,CI,CI,CI,CI,CU,CU,CP)(0,0,w,h,0x1908,0x1406,a.ctypes.data);assert gl('GetError',CU)()==0;return a
def restore(src,bank,mrt=False):
 h,w=src.shape;t=fromarray(src);b=fromarray(bank.reshape(225,3,3) if mrt else bank.reshape(225,9))
 v=run('route_tensor',w,h,{'image':t},{'axis':0,'stage':0})
 v=run('route_tensor',w,h,{'image':v},{'axis':1,'stage':0})
 v=run('tensor',w,h,{'image':v})
 v=run('route_tensor',w,h,{'image':v},{'axis':0,'stage':1})
 v=run('route_tensor',w,h,{'image':v},{'axis':1,'stage':1})
 r=run('route',w,h,{'image':v})
 x=run('lanczos3',w*3,h,{'image':t},{'axis':0})
 x=run('lanczos3',w*3,h*3,{'image':x},{'axis':1})
 if mrt:
  rows=run('phase_mrt',w,h,{'sourceLuma':t,'routing':r,'packedWeights':b},n=3)
  z=run('phase_composite',w*3,h*3,{'row0':rows[0],'row1':rows[1],'row2':rows[2],'lanczosBase':x})
 else:
  z=run('phase_resolve',w*3,h*3,{'sourceLuma':t,'routing':r,'weights':b,'lanczosBase':x})
 a=read(z,w*3,h*3)[...,0].copy()
 gl('FramebufferTexture2D',None,CU,CU,CU,CU,CI)(0x8D40,0x8CE0,0x0DE1,0,0)
 gl('DeleteTextures',None,CI,CP)(len(allocated),(CU*len(allocated))(*allocated));allocated.clear()
 return a
if __name__=='__main__':
 rng=np.random.default_rng(1842)
 bank=rng.normal(0,.01,(9,25,9)).astype(np.float32)
 for a in [np.full((45,80),.36,np.float32),rng.random((45,80),dtype=np.float32)]:
  direct=restore(a,bank);mrt=restore(a,bank,True)
  assert np.isfinite(mrt).all()
  assert np.max(np.abs(direct-mrt))<1e-5
  if np.ptp(a)==0:assert np.max(np.abs(mrt-.36))<1e-5
 print("GPU direct/MRT parity and constant-luma preservation passed")
