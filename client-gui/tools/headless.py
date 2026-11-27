"""Build a resource-only legacy JAR with explicit headless hooks. Never edits the input JAR."""
import struct, zipfile, pathlib, hashlib
U2=lambda x:struct.pack('>H',x)
U4=lambda x:struct.pack('>I',x)
def rewrite_calls(code,replacements):
 """Walk instructions so operands/switch tables are never mistaken for invoke opcodes."""
 result=bytearray(code);patches=dict(replacements);i=0
 sizes={16:2,17:3,18:2,19:3,20:3,132:3,169:2,188:2,197:4,185:5,186:5,200:5,201:5}
 for op in list(range(21,26))+list(range(54,59)):sizes[op]=2
 for op in list(range(153,169))+list(range(178,185))+[187,189,192,193,198,199]:sizes[op]=3
 while i<len(code):
  op=code[i]
  if op in (178,179,180,181,182,183,184) and code[i:i+3] in patches:result[i:i+3]=patches[code[i:i+3]]
  if op in (170,171):
   offset=(i+4)&~3
   if op==170:
    low,high=struct.unpack_from('>ii',code,offset+4);size=offset-i+12+4*(high-low+1)
   else:size=offset-i+8+8*struct.unpack_from('>i',code,offset+4)[0]
  elif op==196:size=6 if code[i+1]==132 else 4
  else:size=sizes.get(op,1)
  i+=size
 assert i==len(code),'Invalid instruction length'
 return bytes(result)
class ClassFile:
 def __init__(self,b):
  self.b=b;self.i=8;self.cp=[None]*self.u2();self.raw=[b'']*len(self.cp);j=1
  while j<len(self.cp):
   start=self.i;t=self.u1()
   if t==1:
    n=self.u2();self.cp[j]=self.take(n).decode('utf8','replace')
   elif t in (7,8):self.cp[j]=(t,self.u2())
   elif t in (9,10,11,12):self.cp[j]=(t,self.u2(),self.u2())
   elif t in (3,4):self.take(4)
   elif t in (5,6):self.take(8)
   else:raise ValueError(t)
   self.raw[j]=b[start:self.i]
   if t in (5,6):j+=1
   j+=1
  self.end=self.i
 def take(self,n):
  x=self.b[self.i:self.i+n];self.i+=n;return x
 def u1(self):return self.take(1)[0]
 def u2(self):return int.from_bytes(self.take(2),'big')
 def u4(self):return int.from_bytes(self.take(4),'big')
 def add(self,entry,raw):
  self.cp.append(entry);self.raw.append(raw);return len(self.cp)-1
 def utf(self,s):return self.add(s,b'\1'+U2(len(s.encode()))+s.encode())
 def clazz(self,s):return self.add(None,b'\7'+U2(self.utf(s)))
 def method(self,name,desc):
  c=self.clazz('pbe/legacy/Bridge');n=self.utf(name);d=self.utf(desc)
  nt=self.add(None,b'\x0c'+U2(n)+U2(d));return self.add(None,b'\x0a'+U2(c)+U2(nt))
 def attrs(self,patch=None,replace=None):
  count=self.u2();out=U2(count)
  for _ in range(count):
   n=self.u2();l=self.u4();v=self.take(l)
   if self.cp[n]=='Code':
    if patch is not None:v=U2(8)+U2(16)+U4(len(patch))+patch+U2(0)+U2(0)
    elif replace:
     k=int.from_bytes(v[4:8],'big');code=v[8:8+k]
     code=rewrite_calls(code,replace)
     v=v[:8]+code+v[8+k:]
   out+=U2(n)+U4(len(v))+v
  return out
 def build(self,name):
  replacements=[]
  for idx,c in list(enumerate(self.cp)):
   if not isinstance(c,tuple) or c[0] not in (9,10):continue
   owner=self.cp[self.cp[c[1]][1]];nt=self.cp[c[2]];mn=self.cp[nt[1]];desc=self.cp[nt[2]]
   if c[0]==9:
    target='nativeStone' if name in ('A','v') and (owner,mn,desc)==('aL','N','Z') else 'auto50Gear' if name=='Auto50Gear' and (owner,mn,desc)==('Auto50Config','eC','Z') else None
    if target:replacements.append((b'\xb2'+U2(idx),b'\xb8'+U2(self.method(target,'()Z'))))
    continue
   targets={('java/lang/Thread','sleep','(J)V'):('sleep','(J)V'),('java/lang/Class','getResourceAsStream','(Ljava/lang/String;)Ljava/io/InputStream;'):('resource','(Ljava/lang/Class;Ljava/lang/String;)Ljava/io/InputStream;'),('java/lang/System','gc','()V'):('gc','()V')}
   if name!='G':targets.update({('G','b','()V'):('filterNormal','()V'),('G','c','()V'):('filterMany','()V'),('G','c','()Z'):('filterReturn','()Z')})
   if name=='A':targets[('G','b','()Z')]=('gearTick','()Z')
   if (owner,mn,desc) in targets:
    target=targets[owner,mn,desc];new=self.method(*target)
    replacements.append((bytes([182 if owner=='java/lang/Class' else 184])+U2(idx),b'\xb8'+U2(new)))
  def hook(n,d,args):return args+b'\xb8'+U2(self.method(n,d))+b'\xb1'
  patches={};originals={}
  if name=='c':
   patches[('a','(Z)V')]=hook('revive','(Z)V',b'\x1a')
   originals[('a','(Z)V')]='pbeOriginalRevive'
  if name=='s':
   patches[('m','()V')]=hook('pkNegativeTick','(Ljava/lang/Object;)V',b'\x2a')
   originals[('m','()V')]='pbeOriginalTick'
   patches[('n','()V')]=hook('pkNegativeStart','(Ljava/lang/Object;)V',b'\x2a')
   originals[('n','()V')]='pbeOriginalStart'
  if name=='bD':
   patches[('a','(Lby;)V')]=hook('send','(Ljava/lang/Object;)V',b'\x2b')
   patches[('a','(Ljava/lang/String;)V')]=b'\xb1'
   patches[('b','()V')]=hook('scheduledDisconnect','(Ljava/lang/Object;)V',b'\x2a')
  if name=='ci':patches[('a','(Lcv;)V')]=hook('menu','(Ljava/lang/Object;)V',b'\x2b')
  if name=='ch':
   for m in ('a','b'):patches[(m,'(Ljava/lang/String;LbZ;I)V')]=hook('input','(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;I)V',b'\x2a\x2b\x2c\x1d')
  if name=='ck':patches[('a','(Ljava/lang/String;LbZ;LbZ;LbZ;)V')]=hook('dialog','(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V',b'\x2b\x2c\x2d\x19\x04')
  # Avoid starting the login/render loop. The engine starts the simulation only after character entry.
  if name=='a':
   patches[('b','()V')]=b'\xb1'
   patches[('b','(Ljava/lang/String;)V')]=hook('notice','(Ljava/lang/String;)V',b'\x2a')
  if name=='A':
   patches[('a','(Ljava/lang/String;)V')]=hook('notice','(Ljava/lang/String;)V',b'\x2a')
   patches[('b','(Lc;)V')]=b'\xb1'
   patches[('a','(II)V')]=b'\xb1'
   patches[('a','(IIII)V')]=b'\xb1'
   patches[('c','(Ljava/lang/String;Ljava/lang/String;)V')]=b'\xb1'
   patches[('a','(Ljava/lang/String;III)V')]=b'\xb1'
   patches[('a','(Ljava/lang/String;I)V')]=b'\xb1'
   patches[('o','()Z')]=b'\x03\xac'
  if name=='bK':
   patches[('j','(Ljava/lang/String;)V')]=b'\xb1'
  if name=='cG':
   patches[('e','(I)Z')]=b'\x1a\xb8'+U2(self.method('goMap','(I)Z'))+b'\xac'
   originals[('e','(I)Z')]='pbeOriginalGoMap'
  if name=='bP':
   patches[('a','(III)V')]=b'\x1a\x1b\x1c\xb8'+U2(self.method('npcMenu','(III)V'))+b'\xb1'
   originals[('a','(III)V')]='pbeOriginalNpcMenu'
  self.i=self.end;out=self.take(6);n=self.u2();out+=U2(n)+self.take(2*n)
  n=self.u2();out+=U2(n)
  for _ in range(n):out+=self.take(6)+self.attrs()
  n=self.u2();out+=U2(n+len(originals));found=set()
  for _ in range(n):
   header=self.take(6);_,ni,di=struct.unpack('>HHH',header);key=(self.cp[ni],self.cp[di]);patch=patches.get(key)
   if key in originals:
    start=self.i
    out+=header[:2]+U2(self.utf(originals[key]))+header[4:]+self.attrs(replace=replacements)
    self.i=start
   if patch is not None:found.add(key)
   out+=header+self.attrs(patch,replacements)
  assert found==set(patches),(name,set(patches)-found)
  out+=self.attrs()
  return self.b[:8]+U2(len(self.cp))+b''.join(self.raw[1:])+out
if __name__=='__main__':
 root=pathlib.Path(__file__).resolve().parents[1]
 source=root.parent/'PBE72_X1.jar'
 assert hashlib.sha256(source.read_bytes()).hexdigest()=='43e3123ffc319d1815fb240588f63904e330c8bca211dbf2043628e98c3e008a', 'Different client JAR: review hook descriptors before building'
 import sys; sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
 from auto50 import graft
 additions=graft(root)
 target=root/'build/classes/legacy/headless.jar';target.parent.mkdir(parents=True,exist_ok=True)
 with zipfile.ZipFile(source) as src,zipfile.ZipFile(target,'w',zipfile.ZIP_DEFLATED) as dst:
  for info in src.infolist():
   if info.filename.startswith('META-INF/'):continue
   b=src.read(info)
   if info.filename.endswith('.class'):b=ClassFile(b).build(info.filename[:-6])
   dst.writestr(info.filename,b)
  for name,b in additions.items():dst.writestr(name+'.class',b)
 print('Headless PBE runtime built with Auto50 task, configuration and equipment logic')
