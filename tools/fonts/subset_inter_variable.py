"""Regenerate the Latin subset of Inter Variable and its CSS unicode-ranges.

The release preloads only the subset, which covers the text Hyperopen renders
(Latin-1, punctuation, currency, arrows, math, shapes and symbols). The full
font stays as a second face for the same family whose unicode-range lists only
the codepoints the subset lacks, so browsers fetch it only for those glyphs.

Usage (needs fontTools: pip install fonttools brotli):

    python3 tools/fonts/subset_inter_variable.py

It writes resources/public/fonts/InterVariable-latin.woff2 and prints the two
unicode-range values that src/styles/base.css must declare.
"""

import pathlib
import subprocess

from fontTools.ttLib import TTFont

ROOT = pathlib.Path(__file__).resolve().parents[2]
FONT_DIR = ROOT / "resources" / "public" / "fonts"
SOURCE = FONT_DIR / "InterVariable.woff2"
SUBSET = FONT_DIR / "InterVariable-latin.woff2"

LATIN_RANGES = [
    (0x0000, 0x00FF), (0x0131, 0x0131), (0x0152, 0x0153), (0x02BB, 0x02BC),
    (0x02C6, 0x02C6), (0x02DA, 0x02DA), (0x02DC, 0x02DC), (0x0304, 0x0304),
    (0x0308, 0x0308), (0x0329, 0x0329), (0x2000, 0x206F), (0x20A0, 0x20C0),
    (0x2100, 0x215F), (0x2190, 0x23FF), (0x25A0, 0x27BF), (0xFE00, 0xFE0F),
    (0xFEFF, 0xFEFF), (0xFFFD, 0xFFFD),
]


def css_range(ranges):
    """CSS unicode-range text for inclusive (low, high) pairs."""
    return ", ".join(
        f"U+{low:04X}" if low == high else f"U+{low:04X}-{high:04X}"
        for low, high in ranges
    )


def collapse(codepoints):
    """Inclusive (low, high) runs of consecutive codepoints."""
    runs = []
    for codepoint in sorted(codepoints):
        if runs and codepoint == runs[-1][1] + 1:
            runs[-1] = (runs[-1][0], codepoint)
        else:
            runs.append((codepoint, codepoint))
    return runs


def latin_codepoints():
    return {cp for low, high in LATIN_RANGES for cp in range(low, high + 1)}


def main():
    subprocess.run(
        [
            "pyftsubset", str(SOURCE),
            f"--unicodes={','.join(f'U+{lo:04X}-{hi:04X}' for lo, hi in LATIN_RANGES)}",
            "--layout-features=*",
            "--flavor=woff2",
            f"--output-file={SUBSET}",
        ],
        check=True,
    )
    full = set(TTFont(SOURCE).getBestCmap())
    print("InterVariable-latin.woff2 unicode-range:")
    print(css_range(LATIN_RANGES))
    print()
    print("InterVariable.woff2 unicode-range:")
    print(css_range(collapse(full - latin_codepoints())))


if __name__ == "__main__":
    main()
