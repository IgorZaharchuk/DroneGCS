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
