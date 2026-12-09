"""Graft only Auto50's three automation classes onto PBE's existing world and socket.

The explicit symbol map is tied to both input SHA256s. No Auto50 controller,
network stack, renderer, login, filesystem logger or duplicate world is bundled.
"""
import hashlib, json, re, zipfile
from headless import ClassFile, U2, U4

IMPORTED = {'o': 'Auto50Task', 'bQ': 'Auto50Config', 'S': 'Auto50Gear'}
BRIDGE = 'pbe/legacy/Auto50Bridge'

def inventory(data):
    c = ClassFile(data)
    c.i = c.end
    c.u2(); name = c.cp[c.cp[c.u2()][1]]; sup = c.u2()
    parent = c.cp[c.cp[sup][1]] if sup else None
    c.take(2*c.u2()); members = set()
    for kind in (9, 10):
        for _ in range(c.u2()):
            flags, ni, di = c.u2(), c.u2(), c.u2()
            members.add((kind, c.cp[ni], c.cp[di]))
            c.attrs()
    return parent, members

def graft(root):
    source = root.parent/'AUTO50_X1.jar'
    assert hashlib.sha256(source.read_bytes()).hexdigest() == '9ba9bb2590b890ebcdbaaf89ea735e8b605a09aa55042150d9d4db052d9ce52f', 'Different Auto50 JAR: review symbol map'
    mapping = json.loads((root/'tools/auto50-map.json').read_text())
    classes, members = mapping['classes'], mapping['members']
    with zipfile.ZipFile(source) as jar:
        data = {n[:-6]: jar.read(n) for n in jar.namelist() if n.endswith('.class')}
    declarations = {n: inventory(b) for n,b in data.items()}
    def resolve(owner, kind, name, descriptor):
        if owner not in declarations: return owner
        parent, declared = declarations[owner]
        return owner if (kind,name,descriptor) in declared else resolve(parent,kind,name,descriptor)
    def descriptor(d):
        return re.sub(r'L([^;]+);', lambda m:'L'+classes.get(m[1],m[1])+';', d)
    def own_name(name):
        return name if name in ('<init>','<clinit>','toString') else 'as_'+name
    output = {}
    for name, target in IMPORTED.items():
        c = ClassFile(data[name]); original = c.cp.copy(); replacements = []
        def clazz(n):
            return c.add(None,b'\x07'+U2(c.utf(n)))
        def reference(tag, owner, method, desc):
            ci=clazz(owner); ni=c.utf(method); di=c.utf(desc)
            nt=c.add(None,b'\x0c'+U2(ni)+U2(di))
            return bytes([tag])+U2(ci)+U2(nt)
        for idx, entry in enumerate(original):
            if not isinstance(entry,tuple): continue
            if entry[0]==7:
                old=original[entry[1]]
                new=descriptor(old) if old.startswith('[') else classes.get(old,old)
                if new!=old: c.raw[idx]=b'\x07'+U2(c.utf(new))
            elif entry[0] in (9,10,11):
                tag,ci,nt=entry; owner=original[original[ci][1]]
                nt=original[nt]; member,desc=original[nt[1]],original[nt[2]]
                declared=resolve(owner,9 if tag==9 else 10,member,desc)
                if declared in IMPORTED:
                    mapped={'owner':classes[owner],'name':member if tag==9 else own_name(member),'descriptor':descriptor(desc)}
                elif owner in data and declared in data:
                    key=' '.join((declared,member,desc))
                    assert key in members, (name,'unmapped',key)
                    mapped=members[key]
                elif owner in data:
                    mapped={'owner':classes[owner],'name':member,'descriptor':descriptor(desc)}
                else: continue
                newtag=10 if mapped.get('static') else tag
                c.raw[idx]=reference(newtag,mapped['owner'],mapped['name'],mapped['descriptor'])
                if mapped.get('static'):
                    # A getfield can be adapted to a static getter with its receiver on stack.
                    for opcode in ([180] if tag==9 else [182,184]):
                        replacements.append((bytes([opcode])+U2(idx),b'\xb8'+U2(idx)))
        c.i=c.end; access_flags=c.u2() | 1; body=U2(access_flags)+c.take(4); count=c.u2(); body+=U2(count)+c.take(2*count)
        count=c.u2(); extra=[('npcMenuIndex','I'),('reconnectAt','J'),('cloneMode','Z')] if name=='o' else []
        body+=U2(count+len(extra))
        for _ in range(count):
            flags,ni,di=c.u2(),c.u2(),c.u2()
            body+=U2(flags)+U2(ni)+U2(c.utf(descriptor(original[di])))+c.attrs()
        for field,desc in extra: body+=U2(9)+U2(c.utf(field))+U2(c.utf(desc))+U2(0)
        count=c.u2(); body+=U2(count+(1 if name=='o' else 0))
        for _ in range(count):
            flags,ni,di=c.u2(),c.u2(),c.u2(); mn,md=original[ni],original[di]
            # The sole drawing method has no place in a headless runtime.
            patch=b'\x1c\xac' if name=='o' and md=='(Lcs;II)I' else None
            body+=U2(flags)+U2(c.utf(own_name(mn)))+U2(c.utf(descriptor(md)))+c.attrs(patch,replacements)
        if name=='o':
            ref=c.add(None,reference(10,BRIDGE,'tick','(Ljava/lang/Object;)V'))
            code=b'\x2a\xb8'+U2(ref)+b'\xb1'
            attr=U2(1)+U2(1)+U4(len(code))+code+U2(0)+U2(0)
            body+=U2(4)+U2(c.utf('m'))+U2(c.utf('()V'))+U2(1)+U2(c.utf('Code'))+U4(len(attr))+attr
        body+=c.attrs()
        result=c.b[:8]+U2(len(c.cp))+b''.join(c.raw[1:])+body
        # Reuse PBE's close-aware sleep/resource hooks in imported methods as well.
        output[target]=ClassFile(result).build(target)
    with zipfile.ZipFile(root.parent/'PBE72_X1.jar') as jar:
        targets={n[:-6]:inventory(jar.read(n)) for n in jar.namelist() if n.endswith('.class')}
    targets.update({n:inventory(b) for n,b in output.items()})
    for source_member,mapped in members.items():
        if mapped['owner']==BRIDGE or mapped['owner']=='pbe/legacy/Bridge': continue
        owner=mapped['owner']; desc=mapped['descriptor']
        symbol=(10 if desc.startswith('(') else 9,mapped['name'],desc)
        while owner in targets:
            parent,declared=targets[owner]
            if symbol in declared: break
            owner=parent
        else: raise AssertionError(('Missing PBE target',source_member,mapped))
    return output
