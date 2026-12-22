#!/usr/bin/env python3
"""Apply a narrow, idempotent fix to a legacy LAME undefined shift."""
from pathlib import Path

source = Path("uvc/libnative/src/main/cpp/module/mp3/lame/VbrTag.c")
text = source.read_text()

old = "#define SHIFT_IN_BITS_VALUE(x,n,v) ( x = (x << (n)) | ( (v) & ~(-1 << (n)) ) )"
new = (
    "#define SHIFT_IN_BITS_VALUE(x,n,v) \\\\n"
    "    ((x) = (unsigned char)((((unsigned int)(unsigned char)(x)) << (n)) | \\\\n"
    "        ((unsigned int)(v) & ((1u << (n)) - 1u))))"
)
if old in text:
    text = text.replace(old, new)
elif new not in text:
    raise SystemExit("LAME bit-field macro anchor not found; refusing an unsafe partial patch")
source.write_text(text)
