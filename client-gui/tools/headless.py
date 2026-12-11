"""Build a shared-ClassLoader, memory-optimized headless legacy JAR. Never edits the input JAR."""
import struct, zipfile, pathlib, hashlib

U2 = lambda x: struct.pack('>H', x)
S2 = lambda x: struct.pack('>h', x)
U4 = lambda x: struct.pack('>I', x)
S4 = lambda x: struct.pack('>i', x)

BASE_SIZES = {16: 2, 17: 3, 18: 2, 19: 3, 20: 3, 132: 3, 169: 2, 188: 2, 197: 4, 185: 5, 186: 5, 200: 5, 201: 5}
for _op in list(range(21, 26)) + list(range(54, 59)):
    BASE_SIZES[_op] = 2
for _op in list(range(153, 169)) + list(range(178, 185)) + [187, 189, 192, 193, 198, 199]:
    BASE_SIZES[_op] = 3

INVERT_IF = {
    153: 154, 154: 153, 155: 156, 156: 155, 157: 158, 158: 157,
    159: 160, 160: 159, 161: 162, 162: 161, 163: 164, 164: 163,
    165: 166, 166: 165, 198: 199, 199: 198,
}


def instr_size(code, i):
    op = code[i]
    if op in (170, 171):
        offset = (i + 4) & ~3
        if op == 170:
            low, high = struct.unpack_from('>ii', code, offset + 4)
            return offset - i + 12 + 4 * (high - low + 1)
        return offset - i + 8 + 8 * struct.unpack_from('>i', code, offset + 4)[0]
    if op == 196:
        return 6 if code[i + 1] == 132 else 4
    return BASE_SIZES.get(op, 1)


def rewrite_calls(code, replacements):
    """Walk instructions so operands/switch tables are never mistaken for invoke opcodes."""
    result = bytearray(code)
    patches = dict(replacements)
    i = 0
    while i < len(code):
        op = code[i]
        if op in (178, 179, 180, 181, 182, 183, 184) and code[i:i + 3] in patches:
            result[i:i + 3] = patches[code[i:i + 3]]
        i += instr_size(code, i)
    assert i == len(code), 'Invalid instruction length'
    return bytes(result)


def param_slots(desc):
    slots = 0
    i = 1
    while desc[i] != ')':
        c = desc[i]
        if c in ('J', 'D'):
            slots += 2
            i += 1
        elif c == 'L':
            slots += 1
            i = desc.index(';', i) + 1
        elif c == '[':
            slots += 1
            i += 1
            while desc[i] == '[':
                i += 1
            if desc[i] == 'L':
                i = desc.index(';', i) + 1
            else:
                i += 1
        else:
            slots += 1
            i += 1
    return slots


def push_int(n):
    if -1 <= n <= 5:
        return bytes([3 + n])
    if -128 <= n <= 127:
        return b'\x10' + struct.pack('>b', n)
    if -32768 <= n <= 32767:
        return b'\x11' + S2(n)
    raise ValueError(f'Integer out of sipush range: {n}')


class ClassFile:
    def __init__(self, b):
        self.b = b
        self.minor, self.major = struct.unpack_from('>HH', b, 4)
        self.i = 8
        self.cp = [None] * self.u2()
        self.raw = [b''] * len(self.cp)
        j = 1
        while j < len(self.cp):
            start = self.i
            t = self.u1()
            if t == 1:
                n = self.u2()
                self.cp[j] = self.take(n).decode('utf8', 'replace')
            elif t in (7, 8):
                self.cp[j] = (t, self.u2())
            elif t in (9, 10, 11, 12):
                self.cp[j] = (t, self.u2(), self.u2())
            elif t in (3, 4):
                self.take(4)
            elif t in (5, 6):
                self.take(8)
            else:
                raise ValueError(t)
            self.raw[j] = b[start:self.i]
            if t in (5, 6):
                j += 1
            j += 1
        self.end = self.i
        self._utf_cache = {}
        self._cls_cache = {}
        self._member_cache = {}
        for idx, e in enumerate(self.cp):
            if isinstance(e, str):
                self._utf_cache.setdefault(e, idx)
        for idx, e in enumerate(self.cp):
            if isinstance(e, tuple) and e[0] == 7 and isinstance(self.cp[e[1]], str):
                self._cls_cache.setdefault(self.cp[e[1]], idx)

    def take(self, n):
        x = self.b[self.i:self.i + n]
        self.i += n
        return x

    def u1(self):
        return self.take(1)[0]

    def u2(self):
        return int.from_bytes(self.take(2), 'big')

    def u4(self):
        return int.from_bytes(self.take(4), 'big')

    def add(self, entry, raw):
        self.cp.append(entry)
        self.raw.append(raw)
        return len(self.cp) - 1

    def utf(self, s):
        if s in self._utf_cache:
            return self._utf_cache[s]
        b = s.encode('utf8')
        idx = self.add(s, b'\1' + U2(len(b)) + b)
        self._utf_cache[s] = idx
        return idx

    def clazz(self, s):
        if s in self._cls_cache:
            return self._cls_cache[s]
        ni = self.utf(s)
        idx = self.add((7, ni), b'\7' + U2(ni))
        self._cls_cache[s] = idx
        return idx

    def ref(self, tag, owner, name, desc):
        key = (tag, owner, name, desc)
        if key in self._member_cache:
            return self._member_cache[key]
        c = self.clazz(owner)
        n = self.utf(name)
        d = self.utf(desc)
        nt = self.add((12, n, d), b'\x0c' + U2(n) + U2(d))
        idx = self.add((tag, c, nt), bytes([tag]) + U2(c) + U2(nt))
        self._member_cache[key] = idx
        return idx

    def method(self, name, desc):
        return self.ref(10, 'pbe/legacy/Bridge', name, desc)

    def attrs(self, patch=None, replace=None, code_patch=None):
        count = self.u2()
        out = U2(count)
        for _ in range(count):
            n = self.u2()
            l = self.u4()
            v = self.take(l)
            if self.cp[n] == 'Code':
                if patch is not None:
                    v = U2(8) + U2(16) + U4(len(patch)) + patch + U2(0) + U2(0)
                else:
                    if code_patch is not None:
                        v = code_patch(v)
                    if replace:
                        k = int.from_bytes(v[4:8], 'big')
                        code = rewrite_calls(v[8:8 + k], replace)
                        v = v[:8] + code + v[8 + k:]
            out += U2(n) + U4(len(v)) + v
        return out

    def build(self, name):
        replacements = []
        for idx, c in list(enumerate(self.cp)):
            if not isinstance(c, tuple) or c[0] not in (9, 10):
                continue
            owner = self.cp[self.cp[c[1]][1]]
            nt = self.cp[c[2]]
            mn = self.cp[nt[1]]
            desc = self.cp[nt[2]]
            if c[0] == 9:
                target = (
                    'nativeStone' if name in ('A', 'v') and (owner, mn, desc) == ('aL', 'N', 'Z')
                    else 'auto50Gear' if name == 'Auto50Gear' and (owner, mn, desc) == ('Auto50Config', 'eC', 'Z')
                    else None
                )
                if target:
                    replacements.append((b'\xb2' + U2(idx), b'\xb8' + U2(self.method(target, '()Z'))))
                continue
            targets = {
                ('java/lang/Thread', 'sleep', '(J)V'): ('sleep', '(J)V'),
                ('java/lang/Class', 'getResourceAsStream', '(Ljava/lang/String;)Ljava/io/InputStream;'): (
                    'resource', '(Ljava/lang/Class;Ljava/lang/String;)Ljava/io/InputStream;'
                ),
                ('java/lang/System', 'gc', '()V'): ('gc', '()V'),
            }
            if name != 'G':
                targets.update({
                    ('G', 'b', '()V'): ('filterNormal', '()V'),
                    ('G', 'c', '()V'): ('filterMany', '()V'),
                    ('G', 'c', '()Z'): ('filterReturn', '()Z'),
                })
            if name == 'A':
                targets[('G', 'b', '()Z')] = ('gearTick', '()Z')
            if name == 'ac':
                targets[('cv', 'addElement', '(Ljava/lang/Object;)V')] = ('addChatTab', '(Ljava/lang/Object;Ljava/lang/Object;)V')
            if (owner, mn, desc) in targets:
                target = targets[owner, mn, desc]
                new = self.method(*target)
                replacements.append((bytes([182 if owner in ('java/lang/Class', 'cv') else 184]) + U2(idx), b'\xb8' + U2(new)))

        def hook(n, d, args):
            return args + b'\xb8' + U2(self.method(n, d)) + b'\xb1'

        patches = {}
        originals = {}
        if name == 'c':
            patches[('a', '(Z)V')] = hook('revive', '(Z)V', b'\x1a')
            originals[('a', '(Z)V')] = 'pbeOriginalRevive'
        if name == 's':
            patches[('m', '()V')] = hook('pkNegativeTick', '(Ljava/lang/Object;)V', b'\x2a')
            originals[('m', '()V')] = 'pbeOriginalTick'
            patches[('n', '()V')] = hook('pkNegativeStart', '(Ljava/lang/Object;)V', b'\x2a')
            originals[('n', '()V')] = 'pbeOriginalStart'
        if name == 'bD':
            patches[('a', '(Lby;)V')] = hook('send', '(Ljava/lang/Object;)V', b'\x2b')
            patches[('a', '(Ljava/lang/String;)V')] = b'\xb1'
            patches[('b', '()V')] = hook('scheduledDisconnect', '(Ljava/lang/Object;)V', b'\x2a')
        if name == 'ci':
            patches[('a', '(Lcv;)V')] = hook('menu', '(Ljava/lang/Object;)V', b'\x2b')
        if name == 'ch':
            for m in ('a', 'b'):
                patches[(m, '(Ljava/lang/String;LbZ;I)V')] = hook(
                    'input', '(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;I)V', b'\x2a\x2b\x2c\x1d'
                )
        if name == 'ck':
            patches[('a', '(Ljava/lang/String;LbZ;LbZ;LbZ;)V')] = hook(
                'dialog', '(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V', b'\x2b\x2c\x2d\x19\x04'
            )
        if name == 'a':
            patches[('b', '()V')] = b'\xb1'
            patches[('b', '(Ljava/lang/String;)V')] = hook('notice', '(Ljava/lang/String;)V', b'\x2a')
        if name == 'A':
            patches[('a', '(Ljava/lang/String;)V')] = hook('notice', '(Ljava/lang/String;)V', b'\x2a')
            patches[('b', '(Lc;)V')] = b'\xb1'
            patches[('a', '(II)V')] = b'\xb1'
            patches[('a', '(IIII)V')] = b'\xb1'
            patches[('c', '(Ljava/lang/String;Ljava/lang/String;)V')] = b'\xb1'
            patches[('a', '(Ljava/lang/String;III)V')] = b'\xb1'
            patches[('a', '(Ljava/lang/String;I)V')] = b'\xb1'
            patches[('o', '()Z')] = b'\x03\xac'
        if name == 'bK':
            patches[('j', '(Ljava/lang/String;)V')] = b'\xb1'
        if name == 'bG':
            patches[('b', '(Ljava/lang/String;[B)V')] = b'\xb1'
        if name == 'cr':
            patches[('a', '(Ljavax/microedition/midlet/MIDlet;)V')] = b'\xb1'
            patches[('a', '()Z')] = b'\x03\xac'
            patches[('b', '(Ljava/lang/String;)V')] = b'\xb1'
            patches[('a', '(J)V')] = b'\xb1'
        if name == 'bP':
            patches[('a', '(III)V')] = b'\x1a\x1b\x1c\xb8' + U2(self.method('npcMenu', '(III)V')) + b'\xb1'
            originals[('a', '(III)V')] = 'pbeOriginalNpcMenu'
            patches[('a', '(II)V')] = b'\xb1'
            patches[('j', '()V')] = b'\xb1'
        if name == 'bH':
            patches[('o', '(Lby;)V')] = b'\xb1'
        if name == 'bL':
            patches[('a', '(S[B)V')] = b'\xb1'
        if name == 'ao':
            for md in ('(SIIBSI)V', '(S[B)V'):
                patches[('a', md)] = b'\xb1'
            patches[('b', '(S[B)V')] = b'\xb1'
            for mn in ('a', 'b', 'c'):
                patches[(mn, '()V')] = b'\xb1'
        if name == 'aI':
            patches[('a', '(I[B)V')] = b'\xb1'
            for mn in ('a', 'c', 'd', 'e'):
                patches[(mn, '()V')] = b'\xb1'
            patches[('a', '(I)Z')] = b'\x03\xac'
        if name in ('ad', 'ag', 'au', 'ba', 'bb', 'cc', 'cf', 'cp'):
            patches[('a', '()V')] = b'\xb1'

        code_patches = {}
        extra_methods = []

        if name == 'aM':
            patches[('a', '(Lby;)V')] = b'\xb1'
        if name == 'cG':
            patches[('e', '(I)Z')] = b'\x1a\xb8' + U2(self.method('goMap', '(I)Z')) + b'\xac'
            originals[('e', '(I)Z')] = 'pbeOriginalGoMap'
            patches[('g', '()V')] = b'\xb1'
            patches[('h', '()V')] = b'\xb1'
            map_bytes_ref = self.method('mapBytes', '(S)[B')

            def patch_cg_clinit(v):
                ms, ml, k = struct.unpack_from('>HHI', v, 0)
                code = v[8:8 + k]
                assert k == 3585 and code[3457:3460] == b'\x03\x3b\x1a' and code[3570] == 0x08
                # Replace /map/0..159 eager preload loop with nops and clear its 7 exception handlers.
                new_code = code[:3457] + (b'\x00' * 113) + code[3570:]
                el = struct.unpack_from('>H', v, 8 + k)[0]
                tail = v[10 + k + 8 * el:]
                return U2(ms) + U2(ml) + U4(k) + new_code + U2(0) + tail

            def patch_cg_f(v):
                k = struct.unpack_from('>I', v, 4)[0]
                code = v[8:8 + k]
                assert len(code) == 96 and code[4] == 0xb2 and code[7] == 0xb2 and code[10] == 0x32
                new_code = code[:4] + code[7:10] + b'\xb8' + U2(map_bytes_ref) + b'\x00' + code[11:]
                return v[:8] + new_code + v[8 + k:]

            code_patches[('<clinit>', '()V')] = patch_cg_clinit
            code_patches[('f', '()V')] = patch_cg_f

        if name == 'bM':
            gf_gJ = self.ref(9, 'bM', 'gJ', 'Ljava/lang/String;')
            gf_a = self.ref(9, 'bM', 'a', 'I')

            def patch_bm_a(v):
                ms, ml, k = struct.unpack_from('>HHI', v, 0)
                guard = (
                    b'\xb2' + U2(gf_gJ) + b'\xc6\x00\x0d'
                    + b'\xb2' + U2(gf_a) + b'\x1a\xa0\x00\x06'
                    + b'\xb1\x00\x00'
                )
                assert len(guard) == 16
                new_code = guard + v[8:8 + k]
                el = struct.unpack_from('>H', v, 8 + k)[0]
                assert el == 0
                return U2(max(ms, 2)) + U2(ml) + U4(len(new_code)) + new_code + v[8 + k:]

            code_patches[('a', '(I)V')] = patch_bm_a

        self.i = self.end
        class_flags_and_names = self.take(6)
        ic = self.u2()
        ifaces = U2(ic) + self.take(2 * ic)
        fc = self.u2()
        fields_out = U2(fc)
        for _ in range(fc):
            fields_out += self.take(6) + self.attrs()
        mc = self.u2()
        methods_list = []
        found = set()
        found_code = set()
        for _ in range(mc):
            header = self.take(6)
            mf, ni, di = struct.unpack('>HHH', header)
            key = (self.cp[ni], self.cp[di])
            patch = patches.get(key)
            cpatch = code_patches.get(key)
            is_lak_stub = (
                name != 'aK'
                and not (mf & 0x0400)
                and key[0] != '<init>'
                and 'LaK;' in key[1]
                and key[1].endswith(')V')
                and patch is None
            )
            if is_lak_stub:
                patch = b'\xb1'
            if key in originals:
                start = self.i
                methods_list.append(header[:2] + U2(self.utf(originals[key])) + header[4:] + self.attrs(replace=replacements))
                self.i = start
            if key in patches:
                found.add(key)
            if cpatch is not None:
                found_code.add(key)
            if name == 'bM' and key == ('a', '(I)V'):
                mf |= 0x0020  # ACC_SYNCHRONIZED for shared immutable language table initialization
            start_m = self.i
            raw_m_attrs = self.attrs(patch, replacements, cpatch)
            if name == 'cD' and key == ('<clinit>', '()V'):
                # Keep cD.a/b/c:[[B in JVM <clinit> (with pc 0..10 nopped) and copy pc 0..10 into pbeClinit()V.
                self.i = start_m
                ac = self.u2()
                cD_init_attrs = U2(ac)
                pbe_clinit_code = None
                for _ in range(ac):
                    an = self.u2()
                    al = self.u4()
                    av = self.take(al)
                    if self.cp[an] == 'Code':
                        k = struct.unpack_from('>I', av, 4)[0]
                        orig_code = av[8:8 + k]
                        assert len(orig_code) == 4244
                        pbe_clinit_code = orig_code[:10] + b'\xb1'
                        av = av[:8] + (b'\x00' * 10) + orig_code[10:] + av[8 + k:]
                    cD_init_attrs += U2(an) + U4(len(av)) + av
                methods_list.append(struct.pack('>HHH', mf, ni, di) + cD_init_attrs)
                pbe_attr = U2(3) + U2(0) + U4(len(pbe_clinit_code)) + pbe_clinit_code + U2(0) + U2(0)
                extra_methods.append(
                    U2(0x0009) + U2(self.utf('pbeClinit')) + U2(self.utf('()V'))
                    + U2(1) + U2(self.utf('Code')) + U4(len(pbe_attr)) + pbe_attr
                )
                continue

            if name == 'a' and key == ('run', '()V'):
                self.i = start_m
                ac = self.u2()
                for _ in range(ac):
                    an = self.u2()
                    al = self.u4()
                    av = self.take(al)
                    if self.cp[an] == 'Code':
                        ms, ml, k = struct.unpack_from('>HHI', av, 0)
                        code = bytearray(av[8:8 + k])
                        assert k == 537 and code[0:14].startswith(b'\x14') and code[524] == 0xa7
                        el = struct.unpack_from('>H', av, 8 + k)[0]
                        excs = [struct.unpack_from('>HHHH', av, 10 + k + 8 * idx) for idx in range(el)]
                        # Preserve original catch Throwable handler (pc 496..503) & printStackTrace (cp idx).
                        curr_ms_ref = struct.unpack_from('>H', code, 453)[0]
                        ar_ref = struct.unpack_from('>H', code, 460)[0]
                        # Patch pc 0..14 (init sleep & a.k=true) -> nop
                        code[0:14] = b'\x00' * 14
                        # Patch pc 452..496 -> compute remaining delay and lreturn
                        ret_block = (
                            b'\xb8' + U2(curr_ms_ref) + b'\x1f\x65\x37\x05'
                            + b'\xb2' + U2(ar_ref) + b'\x85\x37\x07'
                            + b'\x16\x05\x16\x07\x94\x9c\x00\x09'
                            + b'\x16\x07\x16\x05\x65\xad\x0a\xad'
                        )
                        assert len(ret_block) == 29
                        code[452:496] = ret_block + (b'\x00' * (496 - 452 - len(ret_block)))
                        # Patch pc 503..524 -> printStackTrace and return 1000L
                        ps_ref = struct.unpack_from('>H', code, 519)[0]
                        catch_tail = b'\x2b\xb6' + U2(ps_ref) + b'\x11\x03\xe8\x85\xad'
                        code[503:524] = catch_tail + (b'\x00' * (524 - 503 - len(catch_tail)))
                        # Patch pc 524..527 -> return -1L when !a.k
                        code[524:527] = b'\x02\x85\xad'
                        kept_excs = []
                        for s_pc, e_pc, h_pc, ct in excs:
                            if (s_pc, e_pc) in ((382, 398), (14, 524)):
                                kept_excs.append((s_pc, e_pc, h_pc, ct))
                            elif (s_pc, e_pc) == (20, 493):
                                kept_excs.append((20, 452, h_pc, ct))
                        assert len(kept_excs) == 3
                        new_av = (
                            U2(max(ms, 4)) + U2(ml) + U4(k) + bytes(code)
                            + U2(len(kept_excs)) + b''.join(struct.pack('>HHHH', *x) for x in kept_excs)
                            + av[10 + k + 8 * el:]
                        )
                        new_av = self._rewrite_code_attr_calls(new_av, replacements)
                        extra_methods.append(
                            U2(0x0001) + U2(self.utf('pbeTick')) + U2(self.utf('()J'))
                            + U2(1) + U2(self.utf('Code')) + U4(len(new_av)) + new_av
                        )

            if name == 'A' and key == ('o', '()V'):
                self.i = start_m
                ac = self.u2()
                for _ in range(ac):
                    an = self.u2()
                    al = self.u4()
                    av = self.take(al)
                    if self.cp[an] == 'Code':
                        ms, ml, k = struct.unpack_from('>HHI', av, 0)
                        code = bytearray(av[8:8 + k])
                        assert k == 147
                        el = struct.unpack_from('>H', av, 8 + k)[0]
                        excs = [struct.unpack_from('>HHHH', av, 10 + k + 8 * idx) for idx in range(el)]
                        thr_cp = excs[0][3]
                        af_ref = struct.unpack_from('>H', code, 8)[0]
                        ar_ref = struct.unpack_from('>H', code, 14)[0]
                        al_ref = struct.unpack_from('>H', code, 135)[0]
                        init_code = (
                            b'\xb2' + U2(af_ref)
                            + b'\x9a\x00\x0a'
                            + b'\xb8' + U2(ar_ref)
                            + b'\xa7\x00\x04'
                            + b'\x57\xb1'
                        )
                        init_av = (
                            U2(2) + U2(1) + U4(len(init_code)) + init_code
                            + U2(1) + struct.pack('>HHHH', 6, 9, 12, thr_cp) + U2(0)
                        )
                        init_av = self._rewrite_code_attr_calls(init_av, replacements)
                        extra_methods.append(
                            U2(0x0009) + U2(self.utf('pbeWatchInit')) + U2(self.utf('()V'))
                            + U2(1) + U2(self.utf('Code')) + U4(len(init_av)) + init_av
                        )
                        tick_code = bytearray(code[:-1])  # drop dead final void return at 146 after athrow
                        tick_code[0:41] = b'\x00' * 41
                        tick_code[47:53] = b'\x00' * 6
                        tick_code[127:134] = b'\x04\xac\x00\x57\x04\xac\x00'
                        tick_code[134:140] = b'\xb8' + U2(al_ref) + b'\x03\xac\x00'
                        tick_excs = [x for x in excs if x[:2] in ((47, 127), (0, 134))]
                        # Restrict catch range to start after nopped init/sleep
                        mapped_tick_excs = []
                        for s_pc, e_pc, h_pc, ct in tick_excs:
                            mapped_tick_excs.append((53 if s_pc == 47 else 41, e_pc, h_pc, ct))
                        assert len(mapped_tick_excs) == 2
                        tick_av = (
                            U2(ms) + U2(max(ml, 3)) + U4(len(tick_code)) + bytes(tick_code)
                            + U2(len(mapped_tick_excs)) + b''.join(struct.pack('>HHHH', *x) for x in mapped_tick_excs)
                            + av[10 + k + 8 * el:]
                        )
                        tick_av = self._rewrite_code_attr_calls(tick_av, replacements)
                        extra_methods.append(
                            U2(0x0009) + U2(self.utf('pbeWatchTick')) + U2(self.utf('()Z'))
                            + U2(1) + U2(self.utf('Code')) + U4(len(tick_av)) + tick_av
                        )

            methods_list.append(struct.pack('>HHH', mf, ni, di) + raw_m_attrs)

        assert found == set(patches), (name, set(patches) - found)
        assert found_code == set(code_patches), (name, set(code_patches) - found_code)
        class_attrs = self.attrs()
        body = (
            class_flags_and_names
            + ifaces
            + fields_out
            + U2(len(methods_list) + len(extra_methods))
            + b''.join(methods_list)
            + b''.join(extra_methods)
            + class_attrs
        )
        return self.b[:8] + U2(len(self.cp)) + b''.join(self.raw[1:]) + body

    def _rewrite_code_attr_calls(self, v, replacements):
        if not replacements:
            return v
        k = struct.unpack_from('>I', v, 4)[0]
        code = rewrite_calls(v[8:8 + k], replacements)
        return v[:8] + code + v[8 + k:]


SHARED_IMMUTABLE_CLASSES = {'bM'}
SHARED_IMMUTABLE_FIELDS = {('cD', 'a', '[[B'), ('cD', 'b', '[[B'), ('cD', 'c', '[[B')}
STRIP_CODE_SUBATTRS = {'StackMapTable', 'LineNumberTable', 'LocalVariableTable', 'LocalVariableTypeTable'}


def _parse_class(b):
    c = ClassFile(b)
    c.i = c.end
    flags, this_i, sup_i = c.u2(), c.u2(), c.u2()
    this_name = c.cp[c.cp[this_i][1]]
    sup_name = c.cp[c.cp[sup_i][1]] if sup_i else None
    ic = c.u2()
    ifaces = [c.u2() for _ in range(ic)]
    fields = []
    for _ in range(c.u2()):
        ff, ni, di = c.u2(), c.u2(), c.u2()
        fattrs = []
        for _ in range(c.u2()):
            an, al = c.u2(), c.u4()
            fattrs.append((c.cp[an], c.take(al)))
        fields.append((ff, c.cp[ni], c.cp[di], fattrs))
    methods = []
    for _ in range(c.u2()):
        mf, ni, di = c.u2(), c.u2(), c.u2()
        mattrs = []
        for _ in range(c.u2()):
            an, al = c.u2(), c.u4()
            mattrs.append((c.cp[an], c.take(al)))
        methods.append([mf, c.cp[ni], c.cp[di], mattrs])
    cattrs = []
    for _ in range(c.u2()):
        an, al = c.u2(), c.u4()
        cattrs.append((c.cp[an], c.take(al)))
    return {
        'cf': c, 'flags': flags, 'this': this_name, 'sup': sup_name,
        'ifaces': ifaces, 'fields': fields, 'methods': methods, 'attrs': cattrs,
    }


def _rewrite_method_code(cf, code_attr, resolve_static, moved_fields, clinit_map, prepend_bytes):
    ms, ml, k = struct.unpack_from('>HHI', code_attr, 0)
    code = code_attr[8:8 + k]
    el = struct.unpack_from('>H', code_attr, 8 + k)[0]
    excs = [struct.unpack_from('>HHHH', code_attr, 10 + k + 8 * idx) for idx in range(el)]
    sub_count = struct.unpack_from('>H', code_attr, 10 + k + 8 * el)[0]
    pos = 12 + k + 8 * el
    kept_subs = []
    for _ in range(sub_count):
        an, al = struct.unpack_from('>HI', code_attr, pos)
        av = code_attr[pos + 6:pos + 6 + al]
        pos += 6 + al
        if cf.cp[an] not in STRIP_CODE_SUBATTRS:
            kept_subs.append((cf.cp[an], av))

    wrap_ref = cf.method('wrap', '(Ljava/lang/Runnable;)Ljava/lang/Runnable;')
    state0_ref = cf.method('state', '()Lpbe/legacy/PbeStateBase;')
    state1_ref = cf.method('state', '(I)Lpbe/legacy/PbeStateBase;')
    pbestate_cls = cf.clazz('pbe/legacy/PbeState')

    def emit_state(cls_id):
        if cls_id >= 0:
            return push_int(cls_id) + b'\xb8' + U2(state1_ref) + b'\xc0' + U2(pbestate_cls)
        return b'\xb8' + U2(state0_ref) + b'\xc0' + U2(pbestate_cls)

    instrs = []
    orig_to_idx = {}
    i = 0
    while i < len(code):
        orig_to_idx[i] = len(instrs)
        op = code[i]
        sz = instr_size(code, i)
        chunk = code[i:i + sz]
        if op in (178, 179):  # getstatic / putstatic
            idx = struct.unpack_from('>H', code, i + 1)[0]
            e = cf.cp[idx]
            owner = cf.cp[cf.cp[e[1]][1]]
            nt = cf.cp[e[2]]
            fn, fd = cf.cp[nt[1]], cf.cp[nt[2]]
            decl = resolve_static(owner, fn, fd)
            key = (decl, fn, fd)
            if key in moved_fields:
                sf = moved_fields[key]
                cls_id = clinit_map.get(decl, -1)
                fref = cf.ref(9, 'pbe/legacy/PbeState', sf, fd)
                head = emit_state(cls_id)
                if op == 178:
                    chunk = head + b'\xb4' + U2(fref)
                else:
                    if fd in ('J', 'D'):
                        chunk = head + b'\x5b\x57\xb5' + U2(fref)
                    else:
                        chunk = head + b'\x5f\xb5' + U2(fref)
            elif decl != owner:
                chunk = bytes([op]) + U2(cf.ref(9, decl, fn, fd))
            instrs.append(['normal', i, chunk])
        elif op == 183:  # invokespecial Thread.<init>(Runnable)V
            idx = struct.unpack_from('>H', code, i + 1)[0]
            e = cf.cp[idx]
            owner = cf.cp[cf.cp[e[1]][1]]
            nt = cf.cp[e[2]]
            if owner == 'java/lang/Thread' and cf.cp[nt[1]] == '<init>' and cf.cp[nt[2]] == '(Ljava/lang/Runnable;)V':
                chunk = b'\xb8' + U2(wrap_ref) + chunk
            instrs.append(['normal', i, chunk])
        elif (153 <= op <= 167) or op in (198, 199):
            off = struct.unpack_from('>h', code, i + 1)[0]
            instrs.append(['branch16', i, op, i + off, False])
        elif op in (200, 201):
            off = struct.unpack_from('>i', code, i + 1)[0]
            instrs.append(['branch32', i, op, i + off])
        elif op == 170:
            off = (i + 4) & ~3
            dflt, low, high = struct.unpack_from('>iii', code, off)
            targs = [i + t for t in struct.unpack_from(f'>{high - low + 1}i', code, off + 12)]
            instrs.append(['tableswitch', i, i + dflt, low, high, targs])
        elif op == 171:
            off = (i + 4) & ~3
            dflt, np = struct.unpack_from('>ii', code, off)
            pairs = []
            for p in range(np):
                m, t = struct.unpack_from('>ii', code, off + 8 + 8 * p)
                pairs.append((m, i + t))
            instrs.append(['lookupswitch', i, i + dflt, pairs])
        else:
            instrs.append(['normal', i, chunk])
        i += sz
    assert i == len(code)
    orig_to_idx[len(code)] = len(instrs)

    def instr_len(item, pc):
        kind = item[0]
        if kind == 'normal':
            return len(item[2])
        if kind == 'branch16':
            if not item[4]:
                return 3
            return 5 if item[2] == 167 else 8
        if kind == 'branch32':
            return 5
        if kind == 'tableswitch':
            pad = (4 - ((pc + 1) % 4)) % 4
            return 1 + pad + 12 + 4 * len(item[5])
        if kind == 'lookupswitch':
            pad = (4 - ((pc + 1) % 4)) % 4
            return 1 + pad + 8 + 8 * len(item[3])
        raise ValueError(kind)

    pcs = [0] * (len(instrs) + 1)
    while True:
        changed = False
        cur = len(prepend_bytes)
        for idx_i, item in enumerate(instrs):
            if pcs[idx_i] != cur:
                changed = True
                pcs[idx_i] = cur
            cur += instr_len(item, cur)
        if pcs[len(instrs)] != cur:
            changed = True
            pcs[len(instrs)] = cur
        if not changed:
            # Verify all 16-bit branches still fit; widen any overflowing branch16.
            overflowed = False
            for idx_i, item in enumerate(instrs):
                if item[0] == 'branch16' and not item[4]:
                    delta = pcs[orig_to_idx[item[3]]] - pcs[idx_i]
                    if delta < -32768 or delta > 32767:
                        item[4] = True
                        overflowed = True
            if not overflowed:
                break

    out = bytearray(prepend_bytes)
    for idx_i, item in enumerate(instrs):
        pc = pcs[idx_i]
        assert len(out) == pc
        kind = item[0]
        if kind == 'normal':
            out += item[2]
        elif kind == 'branch16':
            tgt = pcs[orig_to_idx[item[3]]]
            if not item[4]:
                out += bytes([item[2]]) + S2(tgt - pc)
            elif item[2] == 167:
                out += b'\xc8' + S4(tgt - pc)
            else:
                inv = INVERT_IF[item[2]]
                out += bytes([inv]) + S2(8) + b'\xc8' + S4(tgt - (pc + 3))
        elif kind == 'branch32':
            tgt = pcs[orig_to_idx[item[3]]]
            out += bytes([item[2]]) + S4(tgt - pc)
        elif kind == 'tableswitch':
            dflt, low, high, targs = item[2], item[3], item[4], item[5]
            pad = (4 - ((pc + 1) % 4)) % 4
            out += b'\xaa' + (b'\x00' * pad) + S4(pcs[orig_to_idx[dflt]] - pc) + S4(low) + S4(high)
            for t in targs:
                out += S4(pcs[orig_to_idx[t]] - pc)
        elif kind == 'lookupswitch':
            dflt, pairs = item[2], item[3]
            pad = (4 - ((pc + 1) % 4)) % 4
            out += b'\xab' + (b'\x00' * pad) + S4(pcs[orig_to_idx[dflt]] - pc) + S4(len(pairs))
            for m, t in pairs:
                out += S4(m) + S4(pcs[orig_to_idx[t]] - pc)

    new_excs = b''.join(
        struct.pack('>HHHH', pcs[orig_to_idx[s]], pcs[orig_to_idx[e]], pcs[orig_to_idx[h]], ct)
        for s, e, h, ct in excs
    )
    new_subs = U2(len(kept_subs)) + b''.join(U2(cf.utf(an)) + U4(len(av)) + av for an, av in kept_subs)
    return U2(ms + 5) + U2(ml) + U4(len(out)) + bytes(out) + U2(len(excs)) + new_excs + new_subs


def _make_sync_wrapper(cf, owner, sync_id, mn, md, flags, ensure_cls_id):
    p_slots = param_slots(md)
    lock_local = p_slots
    exc_local = p_slots + 1
    max_locals = p_slots + 2
    lock_ref = cf.method('lock', '(I)Ljava/lang/Object;')
    sync_ref = cf.ref(10, owner, mn + '$pbeSync', md)

    code = bytearray()
    if ensure_cls_id >= 0:
        ensure_ref = cf.method('ensureInit', '(I)V')
        code += push_int(ensure_cls_id) + b'\xb8' + U2(ensure_ref)
    code += push_int(sync_id) + b'\xb8' + U2(lock_ref)
    code += b'\x59'
    code += (bytes([0x4b + lock_local]) if lock_local <= 3 else b'\x3a' + bytes([lock_local]))
    code += b'\xc2'  # monitorenter
    try_start = len(code)

    slot = 0
    i = 1
    while md[i] != ')':
        c = md[i]
        if c == 'J':
            code += bytes([0x1e + slot]) if slot <= 3 else b'\x16' + bytes([slot])
            slot += 2
            i += 1
        elif c == 'D':
            code += bytes([0x26 + slot]) if slot <= 3 else b'\x18' + bytes([slot])
            slot += 2
            i += 1
        elif c == 'F':
            code += bytes([0x22 + slot]) if slot <= 3 else b'\x17' + bytes([slot])
            slot += 1
            i += 1
        elif c in ('L', '['):
            code += bytes([0x2a + slot]) if slot <= 3 else b'\x19' + bytes([slot])
            slot += 1
            if c == '[':
                while md[i] == '[':
                    i += 1
            if md[i] == 'L':
                i = md.index(';', i) + 1
            else:
                i += 1
        else:
            code += bytes([0x1a + slot]) if slot <= 3 else b'\x15' + bytes([slot])
            slot += 1
            i += 1

    code += b'\xb8' + U2(sync_ref)
    code += (bytes([0x2a + lock_local]) if lock_local <= 3 else b'\x19' + bytes([lock_local]))
    code += b'\xc3'  # monitorexit
    try_end = len(code)

    ret_char = md[md.index(')') + 1]
    if ret_char == 'V':
        code += b'\xb1'
    elif ret_char == 'J':
        code += b'\xad'
    elif ret_char == 'F':
        code += b'\xae'
    elif ret_char == 'D':
        code += b'\xaf'
    elif ret_char in ('L', '['):
        code += b'\xb0'
    else:
        code += b'\xac'

    catch_pc = len(code)
    code += (bytes([0x4b + exc_local]) if exc_local <= 3 else b'\x3a' + bytes([exc_local]))
    code += (bytes([0x2a + lock_local]) if lock_local <= 3 else b'\x19' + bytes([lock_local]))
    code += b'\xc3'  # monitorexit
    mon_end = len(code)
    code += (bytes([0x2a + exc_local]) if exc_local <= 3 else b'\x19' + bytes([exc_local]))
    code += b'\xbf'  # athrow

    excs = struct.pack('>HHHH', try_start, try_end, catch_pc, 0) + struct.pack('>HHHH', catch_pc, mon_end, catch_pc, 0)
    code_attr = U2(max(p_slots + 2, 3)) + U2(max_locals) + U4(len(code)) + bytes(code) + U2(2) + excs + U2(0)
    return [(flags & ~0x0020, mn, md, [('Code', code_attr)])]


def _build_pbe_state_class(moved_fields, num_init, num_locks):
    cp = [None]
    raw = [b'']
    utf_cache = {}
    cls_cache = {}

    def utf(s):
        if s in utf_cache:
            return utf_cache[s]
        b = s.encode('utf8')
        cp.append(s)
        raw.append(b'\1' + U2(len(b)) + b)
        utf_cache[s] = len(cp) - 1
        return len(cp) - 1

    def clazz(s):
        if s in cls_cache:
            return cls_cache[s]
        ni = utf(s)
        cp.append((7, ni))
        raw.append(b'\7' + U2(ni))
        cls_cache[s] = len(cp) - 1
        return len(cp) - 1

    def mref(owner, name, desc):
        c = clazz(owner)
        n = utf(name)
        d = utf(desc)
        nt = len(cp)
        cp.append((12, n, d))
        raw.append(b'\x0c' + U2(n) + U2(d))
        cp.append((10, c, nt))
        raw.append(b'\x0a' + U2(c) + U2(nt))
        return len(cp) - 1

    this_i = clazz('pbe/legacy/PbeState')
    sup_i = clazz('pbe/legacy/PbeStateBase')
    base_init = mref('pbe/legacy/PbeStateBase', '<init>', '(II)V')

    fields_out = bytearray(U2(len(moved_fields)))
    for (_, _, fd), sf in moved_fields.items():
        fields_out += U2(0x0001) + U2(utf(sf)) + U2(utf(fd)) + U2(0)

    init_code = b'\x2a' + push_int(num_init) + push_int(num_locks) + b'\xb7' + U2(base_init) + b'\xb1'
    code_attr = U2(3) + U2(1) + U4(len(init_code)) + init_code + U2(0) + U2(0)
    methods_out = U2(1) + U2(0x0001) + U2(utf('<init>')) + U2(utf('()V')) + U2(1) + U2(utf('Code')) + U4(len(code_attr)) + code_attr
    header = b'\xca\xfe\xba\xbe' + U2(0) + U2(49) + U2(len(cp)) + b''.join(raw[1:])
    body = U2(0x0031) + U2(this_i) + U2(sup_i) + U2(0) + bytes(fields_out) + methods_out + U2(0)
    return header + body


def _build_pbe_clinit_class(clinit_list):
    cp = [None]
    raw = [b'']
    utf_cache = {}

    def utf(s):
        if s in utf_cache:
            return utf_cache[s]
        b = s.encode('utf8')
        cp.append(s)
        raw.append(b'\1' + U2(len(b)) + b)
        utf_cache[s] = len(cp) - 1
        return len(cp) - 1

    def clazz(s):
        ni = utf(s)
        cp.append((7, ni))
        raw.append(b'\7' + U2(ni))
        return len(cp) - 1

    def mref(owner, name, desc):
        c = clazz(owner)
        n = utf(name)
        d = utf(desc)
        nt = len(cp)
        cp.append((12, n, d))
        raw.append(b'\x0c' + U2(n) + U2(d))
        cp.append((10, c, nt))
        raw.append(b'\x0a' + U2(c) + U2(nt))
        return len(cp) - 1

    this_i = clazz('pbe/legacy/PbeClinit')
    sup_i = clazz('java/lang/Object')
    refs = [mref(cn, 'pbeClinit', '()V') for cn in clinit_list]

    n = len(clinit_list)
    if n == 0:
        code = b'\xb1'
    else:
        code = bytearray(b'\x1a\xaa\x00\x00')  # iload_0, tableswitch, 2 pad bytes -> pc=4
        cases_start = 4 + 12 + 4 * n
        dflt_pc = cases_start + 4 * n
        code += S4(dflt_pc - 1) + S4(0) + S4(n - 1)
        for idx in range(n):
            code += S4((cases_start + 4 * idx) - 1)
        for r in refs:
            code += b'\xb8' + U2(r) + b'\xb1'
        code += b'\xb1'
        code = bytes(code)

    code_attr = U2(1) + U2(1) + U4(len(code)) + code + U2(0) + U2(0)
    methods_out = U2(1) + U2(0x0009) + U2(utf('init')) + U2(utf('(I)V')) + U2(1) + U2(utf('Code')) + U4(len(code_attr)) + code_attr
    header = b'\xca\xfe\xba\xbe' + U2(0) + U2(49) + U2(len(cp)) + b''.join(raw[1:])
    body = U2(0x0031) + U2(this_i) + U2(sup_i) + U2(0) + U2(0) + methods_out + U2(0)
    return header + body


def rewrite_shared_static(classes):
    parsed = {cn: _parse_class(b) for cn, b in classes.items()}
    declarations = {
        cn: (p['sup'], {(fn, fd) for _, fn, fd, _ in p['fields']})
        for cn, p in parsed.items()
    }

    def resolve_static(owner, fn, fd):
        cur = owner
        while cur in declarations:
            sup, fset = declarations[cur]
            if (fn, fd) in fset:
                return cur
            cur = sup
        return owner

    moved_fields = {}
    fidx = 0
    for cn in sorted(parsed):
        p = parsed[cn]
        for ff, fn, fd, _ in p['fields']:
            if (ff & 0x0008) and cn not in SHARED_IMMUTABLE_CLASSES and (cn, fn, fd) not in SHARED_IMMUTABLE_FIELDS:
                moved_fields[(cn, fn, fd)] = f'f{fidx}'
                fidx += 1

    clinit_list = []
    for cn in sorted(parsed):
        if cn in SHARED_IMMUTABLE_CLASSES:
            continue
        has_clinit = any(mn in ('<clinit>', 'pbeClinit') and md == '()V' for _, mn, md, _ in parsed[cn]['methods'])
        if has_clinit:
            clinit_list.append(cn)
    clinit_map = {cn: idx for idx, cn in enumerate(clinit_list)}

    sync_classes = []
    for cn in sorted(parsed):
        if cn in SHARED_IMMUTABLE_CLASSES:
            continue
        if any((mf & 0x0008) and (mf & 0x0020) for mf, _, _, _ in parsed[cn]['methods']):
            sync_classes.append(cn)
    sync_map = {cn: idx for idx, cn in enumerate(sync_classes)}

    rewritten = {}
    for cn, p in parsed.items():
        cf = p['cf']
        kept_fields = [
            f for f in p['fields']
            if (cn, f[1], f[2]) not in moved_fields
        ]
        cls_init_id = clinit_map.get(cn, -1)
        new_methods = []
        for mf, mn, md, mattrs in p['methods']:
            if mn == '<clinit>' and cn != 'cD' and cn not in SHARED_IMMUTABLE_CLASSES:
                mn = 'pbeClinit'
                mf = 0x0009
            if cn in sync_map and (mf & 0x0008) and (mf & 0x0020):
                wrapper = _make_sync_wrapper(cf, cn, sync_map[cn], mn, md, mf, cls_init_id)
                new_methods.extend(wrapper)
                mn = mn + '$pbeSync'
                mf = (mf & ~0x0020 & ~0x0007) | 0x0002
                need_ensure = False
            else:
                need_ensure = (
                    cls_init_id >= 0
                    and (mn == '<init>' or ((mf & 0x0008) and mn not in ('pbeClinit', '<clinit>')))
                )
            prepend = (
                push_int(cls_init_id) + b'\xb8' + U2(cf.method('ensureInit', '(I)V'))
                if need_ensure else b''
            )
            rewritten_attrs = []
            for an, av in mattrs:
                if an == 'Code':
                    av = _rewrite_method_code(cf, av, resolve_static, moved_fields, clinit_map, prepend)
                rewritten_attrs.append((an, av))
            new_methods.append((mf, mn, md, rewritten_attrs))

        major = min(cf.major, 49)
        minor = 0 if cf.major > 49 else cf.minor
        fields_bin = bytearray(U2(len(kept_fields)))
        for ff, fn, fd, fattrs in kept_fields:
            fields_bin += U2(ff) + U2(cf.utf(fn)) + U2(cf.utf(fd)) + U2(len(fattrs))
            for an, av in fattrs:
                fields_bin += U2(cf.utf(an)) + U4(len(av)) + av

        methods_bin = bytearray(U2(len(new_methods)))
        for mf, mn, md, mattrs in new_methods:
            methods_bin += U2(mf) + U2(cf.utf(mn)) + U2(cf.utf(md)) + U2(len(mattrs))
            for an, av in mattrs:
                methods_bin += U2(cf.utf(an)) + U4(len(av)) + av

        cattrs_bin = bytearray(U2(len(p['attrs'])))
        for an, av in p['attrs']:
            cattrs_bin += U2(cf.utf(an)) + U4(len(av)) + av

        super_idx = cf.clazz(p['sup']) if p['sup'] else 0
        ifaces_bin = U2(len(p['ifaces'])) + b''.join(U2(x) for x in p['ifaces'])
        header = b'\xca\xfe\xba\xbe' + U2(minor) + U2(major) + U2(len(cf.cp)) + b''.join(cf.raw[1:])
        rewritten[cn] = (
            header
            + U2(p['flags'] | 0x0001) + U2(cf.clazz(cn)) + U2(super_idx)
            + ifaces_bin
            + bytes(fields_bin)
            + bytes(methods_bin)
            + bytes(cattrs_bin)
        )

    rewritten['pbe/legacy/PbeState'] = _build_pbe_state_class(moved_fields, len(clinit_list), len(sync_classes))
    rewritten['pbe/legacy/PbeClinit'] = _build_pbe_clinit_class(clinit_list)

    meta_lines = []
    for idx, cn in enumerate(clinit_list):
        meta_lines.append(f'C\t{cn.replace("/", ".")}\t{idx}')
    for (cn, fn, fd), sf in moved_fields.items():
        meta_lines.append(f'F\t{cn.replace("/", ".")}\t{fn}\t{fd}\t{sf}')
    for cn in sorted(parsed):
        for ff, fn, fd, _ in parsed[cn]['fields']:
            if (ff & 0x0008) and (cn in SHARED_IMMUTABLE_CLASSES or (cn, fn, fd) in SHARED_IMMUTABLE_FIELDS):
                meta_lines.append(f'S\t{cn.replace("/", ".")}\t{fn}\t{fd}')
    return rewritten, ('\n'.join(meta_lines) + '\n').encode('utf8')


if __name__ == '__main__':
    root = pathlib.Path(__file__).resolve().parents[1]
    source = root.parent / 'PBE72_X1.jar'
    assert hashlib.sha256(source.read_bytes()).hexdigest() == '43e3123ffc319d1815fb240588f63904e330c8bca211dbf2043628e98c3e008a', (
        'Different client JAR: review hook descriptors before building'
    )
    import sys
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
    from auto50 import graft

    additions = graft(root)
    phase1_classes = {}
    resources = {}
    with zipfile.ZipFile(source) as src:
        for info in src.infolist():
            if info.filename.startswith('META-INF/'):
                continue
            b = src.read(info)
            if info.filename.endswith('.class'):
                cn = info.filename[:-6]
                phase1_classes[cn] = ClassFile(b).build(cn)
            else:
                if info.filename.endswith('.png') and len(b) > 45 and b[:8] == b'\x89PNG\r\n\x1a\n' and b[12:16] == b'IHDR':
                    w, h = struct.unpack('>II', b[16:24])
                    assert 1 <= w <= 32768 and 1 <= h <= 32768, (info.filename, w, h)
                    b = b[:33] + b'\x00\x00\x00\x00IEND\xaeB`\x82'
                resources[info.filename] = b

    for name, b in additions.items():
        phase1_classes[name] = b

    rewritten_classes, meta_bytes = rewrite_shared_static(phase1_classes)

    target = root / 'build/classes/legacy/headless.jar'
    target.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(target, 'w', zipfile.ZIP_DEFLATED) as dst:
        for fname, b in resources.items():
            dst.writestr(fname, b)
        for cn, b in rewritten_classes.items():
            dst.writestr(cn + '.class', b)
        dst.writestr('pbe/legacy/pbe-state-meta.txt', meta_bytes)
    print(f'Headless PBE runtime built with shared ClassLoader ({len(rewritten_classes)} classes)')
