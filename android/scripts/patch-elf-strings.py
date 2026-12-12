#!/usr/bin/env python3
"""在不改变 ELF 布局的前提下，原地改写动态段字符串（NEEDED / SONAME / RUNPATH）。

新字符串长度必须 <= 旧字符串，多余字节用 NUL 填充。
不使用 patchelf：patchelf 会重排段，Android 链接器可能读到损坏的
DT_HASH/DT_GNU_HASH 或找不到符号。

用法: patch-elf-strings.py FILE TAG:OLD=NEW [...]
  TAG 为 needed、soname 或 runpath（runpath 同时匹配 DT_RPATH）
"""
import struct, sys

DT = {"needed": (1,), "soname": (14,), "runpath": (29, 15)}

def main():
    path, specs = sys.argv[1], sys.argv[2:]
    data = bytearray(open(path, "rb").read())
    assert data[:4] == b"\x7fELF" and data[4] == 2 and data[5] == 1, "仅支持 ELF64 小端"
    e_phoff, = struct.unpack_from("<Q", data, 0x20)
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 0x36)
    loads, dyn = [], None
    for i in range(e_phnum):
        p_type, _, p_offset, p_vaddr, _, p_filesz, _, _ = struct.unpack_from("<IIQQQQQQ", data, e_phoff + i * e_phentsize)
        if p_type == 1: loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2: dyn = (p_offset, p_filesz)
    assert dyn, "没有 PT_DYNAMIC"
    def v2o(v):
        for va, off, sz in loads:
            if va <= v < va + sz: return v - va + off
        raise ValueError(hex(v))
    entries = []
    for i in range(dyn[1] // 16):
        tag, val = struct.unpack_from("<qQ", data, dyn[0] + i * 16)
        if tag == 0: break
        entries.append((tag, val))
    strtab = v2o(next(v for t, v in entries if t == 5))
    strsz = next(v for t, v in entries if t == 10)
    def getstr(off):
        end = data.index(b"\0", strtab + off)
        return data[strtab + off:end].decode()
    for spec in specs:
        tag, rest = spec.split(":", 1)
        old, new = rest.split("=", 1)
        assert len(new.encode()) <= len(old.encode()), f"{new} 比 {old} 长"
        hits = [v for t, v in entries if t in DT[tag] and getstr(v) == old]
        if not hits:
            print(f"  {path}: 未找到 {tag} {old}（跳过）"); continue
        for off in set(hits):
            assert off + len(old) < strsz
            b = new.encode().ljust(len(old), b"\0")
            data[strtab + off:strtab + off + len(old)] = b
            print(f"  {path}: {tag} {old} -> {new}")
    open(path, "wb").write(data)

if __name__ == "__main__":
    main()
