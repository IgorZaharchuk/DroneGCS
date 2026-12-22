#!/usr/bin/env python3
"""Apply a narrow, idempotent fix to a legacy LAME undefined shift."""
from pathlib import Path

source = Path("uvc/libnative/src/main/cpp/module/mp3/lame/VbrTag.c")
text = source.read_text()

old = "#define SHIFT_IN_BITS_VALUE(x,n,v) ( x = (x << (n)) | ( (v) & ~(-1 << (n)) ) )"
new = "#define SHIFT_IN_BITS_VALUE(x,n,v) ((x) = (unsigned char)((((unsigned int)(unsigned char)(x)) << (n)) | ((unsigned int)(v) & ((1u << (n)) - 1u))))"
if old in text:
    text = text.replace(old, new)
elif new not in text:
    raise SystemExit("LAME bit-field macro anchor not found; refusing an unsafe partial patch")
source.write_text(text)

header = Path("uvc/libnative/src/main/cpp/module/mp3/lame/VbrTag.h")
header_text = header.read_text()
header_text = header_text.replace(
    "/* toc may be NULL*/",
    "/* TOC storage is fixed-size; TOC_FLAG indicates whether it is populated. */",
)
header_text = header_text.replace(
    "unsigned char toc[NUMTOCENTRIES]; /* may be NULL if toc not desired */",
    "unsigned char toc[NUMTOCENTRIES]; /* fixed-size table, populated when TOC_FLAG is set */",
)
header.write_text(header_text)

old_toc_guard = """        if (pTagData->toc != NULL) {
            for (i = 0; i < NUMTOCENTRIES; i++)
                pTagData->toc[i] = buf[i];
        }"""
new_toc_copy = """        for (i = 0; i < NUMTOCENTRIES; i++)
            pTagData->toc[i] = buf[i];"""
if old_toc_guard in text:
    text = text.replace(old_toc_guard, new_toc_copy)
elif new_toc_copy not in text:
    raise SystemExit("LAME TOC copy anchor not found; refusing an unsafe partial patch")
source.write_text(text)

# LAME SET_OPTION compares both integer and floating-point encoder settings.
# Explicit double conversion keeps fabs semantics while avoiding fabs(int) warnings.
presets = Path("uvc/libnative/src/main/cpp/module/mp3/lame/presets.c")
presets_text = presets.read_text()
presets_text = presets_text.replace(
    "else if (!(fabs(lame_get_##opt(gfp) - def) > 0)) \\",
    "else if (!(fabs((double)(lame_get_##opt(gfp) - def)) > 0.0)) \\",
)
if "fabs(lame_get_##opt(gfp) - def)" in presets_text:
    raise SystemExit("LAME SET_OPTION fabs(int) anchor was not fully patched")
presets.write_text(presets_text)

machine = Path("uvc/libnative/src/main/cpp/module/mp3/lame/machine.h")
machine_text = machine.read_text()
machine_text = machine_text.replace("(fabs(a) > fabs(b))", "(fabs((double)(a)) > fabs((double)(b)))")
machine_text = machine_text.replace("fabs((a)-(b))", "fabs((double)(a) - (double)(b))")
machine_text = machine_text.replace("fabs(a) * 1e-6f", "fabs((double)(a)) * 1e-6")
machine_text = machine_text.replace("fabs(b) * 1e-6f", "fabs((double)(b)) * 1e-6")
if "fabs(b)" in machine_text or "fabs(a)" in machine_text:
    raise SystemExit("LAME EQ macro fabs(int) anchor was not fully patched")
machine.write_text(machine_text)
