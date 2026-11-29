"""Renders docs/assets/checkout-demo.gif from a REAL transcript of `java scripts/demo/Demo.java showcase`.

    java scripts/demo/Demo.java showcase | tee docs/assets/checkout-demo.transcript.txt
    python docs/assets/render_demo_gif.py docs/assets/checkout-demo.transcript.txt

Nothing is invented: every line in the animation is a line of the transcript, in order. Pauses
follow the recorded timestamps, compressed to 0.35 to 1.6 s per line so the GIF stays short. A
manifest (checkout-demo.manifest.json) records the source, the size and a hash of the transcript.
"""
import hashlib
import json
import os
import re
import sys
from datetime import datetime, timezone

from PIL import Image, ImageDraw, ImageFont

HERE = os.path.dirname(os.path.abspath(__file__))
W, H = 1000, 470
BG, FG, DIM, ACCENT, OK, WARN = (24, 26, 33), (220, 223, 228), (120, 126, 138), (97, 175, 239), (152, 195, 121), (229, 192, 123)


def font(size):
    for path in ("C:/Windows/Fonts/consola.ttf", "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
                 "/System/Library/Fonts/Menlo.ttc"):
        if os.path.exists(path):
            return ImageFont.truetype(path, size)
    return ImageFont.load_default(size=size)


def colour(text):
    if re.search(r"never oversold|no duplicate|compensated|CONFIRMED", text):
        return OK
    if re.search(r"FAILED|COMPENSATING|reject", text):
        return WARN
    return FG


def frame(lines, title, f, small):
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    d.rectangle([0, 0, W, 34], fill=(40, 44, 52))
    for i, c in enumerate([(224, 108, 117), (229, 192, 123), (152, 195, 121)]):
        d.ellipse([14 + i * 22, 11, 26 + i * 22, 23], fill=c)
    d.text((90, 9), title, font=small, fill=DIM)
    y = 48
    for ts, text in lines[-16:]:
        d.text((16, y), ts, font=f, fill=DIM)
        d.text((112, y), text, font=f, fill=colour(text))
        y += 25
    return img


def main():
    src = sys.argv[1]
    raw = open(src, encoding="utf-8").read()
    entries = []
    for line in raw.splitlines():
        m = re.match(r"\[\s*([0-9.]+)s\] (.*)", line)
        if m:
            entries.append((float(m.group(1)), m.group(2)))
    if not entries:
        raise SystemExit("no transcript lines found")
    f, small = font(17), font(14)
    title = "java scripts/demo/Demo.java showcase   (real run against the local Compose stack)"
    frames, durations, shown = [], [], []
    for i, (t, text) in enumerate(entries):
        shown.append((f"[{t:6.2f}s]", text))
        frames.append(frame(shown, title, f, small))
        nxt = entries[i + 1][0] if i + 1 < len(entries) else t + 3
        durations.append(int(min(1600, max(350, (nxt - t) * 250))))
    durations[-1] = 4000
    out = os.path.join(HERE, "checkout-demo.gif")
    frames[0].save(out, save_all=True, append_images=frames[1:], duration=durations, loop=0, optimize=True)
    manifest = {
        "output": "docs/assets/checkout-demo.gif",
        "bytes": os.path.getsize(out),
        "frames": len(frames),
        "source_script": "scripts/demo/Demo.java (mode: showcase)",
        "renderer": "docs/assets/render_demo_gif.py",
        "transcript": os.path.relpath(os.path.abspath(src), os.path.dirname(os.path.dirname(HERE))).replace("\\", "/"),
        "transcript_sha256": hashlib.sha256(raw.encode("utf-8")).hexdigest(),
        "rendered_utc": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "note": "Every line is copied from the transcript of a real run; timings are compressed.",
    }
    with open(os.path.join(HERE, "checkout-demo.manifest.json"), "w", encoding="utf-8", newline="\n") as fh:
        json.dump(manifest, fh, indent=2)
        fh.write("\n")
    print(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    main()
