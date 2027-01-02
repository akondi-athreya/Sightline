#!/usr/bin/env python3
"""Where would Sightline put the yellow box on these photos? Prints numbers only: no photo, name or place leaves the computer.

    python3 check_photos.py FOLDER            (JPG, PNG or WEBP photos; save HEIC as JPG first)

Needs Python 3.11+ and: pip install numpy pillow ai-edge-litert
Reads the two model files from this repository's coach/src/main/assets.

It follows SceneFrameFinder.kt and SubjectFit.kt for a phone held upright. "0.9.17" is that version's rules, "aimed"
keeps to the middle of the screen, "closer" also comes close around the thing there, as the app does now.
The photos are finished ones, so each is treated as if the camera were pointed at its middle.
"""
import pathlib, sys
import numpy as np
from PIL import Image, ImageOps
try:
    from ai_edge_litert.interpreter import Interpreter
except ImportError:
    from tensorflow.lite import Interpreter

ASSETS = pathlib.Path(__file__).resolve().parents[3] / "coach/src/main/assets"
SHAPES = {"3:4": 3 / 4, "4:5": 4 / 5, "1:1": 1.0, "9:16": 9 / 16}
FURNITURE = {61, 62, 64, 66}                                             # chair, couch, bed, dining table
HOUSEHOLD = {69, 71, 72, 73, 74, 75, 76, 77, 78, 79, 80, 81, 9, 10, 12, 13}


def area(b): return (b[..., 2] - b[..., 0]) * (b[..., 3] - b[..., 1])
def shared(a, b):
    w = np.minimum(a[..., 2], b[..., 2]) - np.maximum(a[..., 0], b[..., 0])
    h = np.minimum(a[..., 3], b[..., 3]) - np.maximum(a[..., 1], b[..., 1])
    return np.clip(w, 0, None) * np.clip(h, 0, None)


class Detector:
    def __init__(self, file):
        self.net = Interpreter(str(file), num_threads=4); self.net.allocate_tensors()
        self.out = [o["index"] for o in self.net.get_output_details()]
        rows = []
        for level in range(3, 8):
            s = 2 ** level; c = (np.arange(int(np.ceil(320 / s))) + .5) * s; yy, xx = np.meshgrid(c, c, indexing="ij")
            rows.append(np.stack([np.stack([yy, xx, np.full_like(yy, 3 * s * 2 ** (o / 3) * ay), np.full_like(yy, 3 * s * 2 ** (o / 3) * ax)], -1)
                                  for o in range(3) for ax, ay in ((1, 1), (1.4, .7), (.7, 1.4))], 2).reshape(-1, 4))
        self.a = np.concatenate(rows)

    def __call__(self, im):
        n, a = self.net, self.a
        n.set_tensor(n.get_input_details()[0]["index"], np.asarray(im.resize((320, 320), 2), "u1")[None]); n.invoke()
        s, b = (n.get_tensor(i)[0] for i in self.out)
        cy, cx = b[:, 0] * a[:, 2] + a[:, 0], b[:, 1] * a[:, 3] + a[:, 1]; h, w = np.exp(b[:, 2]) * a[:, 2], np.exp(b[:, 3]) * a[:, 3]
        box = np.stack([cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2], 1).clip(0, 320) / 320; best = s.max(1); out = []
        for i in sorted(np.where(best >= .4)[0], key=lambda i: -best[i]):
            if all(shared(box[i], o[2]) / (area(box[i]) + area(o[2]) - shared(box[i], o[2])) < .5 for o in out):
                out.append((int(s[i].argmax()), float(best[i]), box[i]))
        return out


def together(boxes):
    boxes = [b for b in boxes if area(b) >= .008]
    if not boxes: return None
    most = max(map(area, boxes)); b = np.array([b for b in boxes if area(b) >= .25 * most])
    return np.array([*b[:, :2].min(0), *b[:, 2:].max(0)])


class Picker:
    def __init__(self, file):
        self.net = n = Interpreter(str(file), num_threads=4); n.allocate_tensors()
        self.x, self.b = (i["index"] for i in sorted(n.get_input_details(), key=lambda i: -len(i["shape"])))
        outs = sorted(n.get_output_details(), key=lambda o: len(o["shape"])); self.r = outs[0]["index"]; self.m = outs[1]["index"]

    def once(self, x, boxes):
        n = self.net; n.set_tensor(self.x, x.astype("f")); n.set_tensor(self.b, np.concatenate([boxes, np.repeat(boxes[-1:], 400 - len(boxes), 0)]).astype("f"))
        n.invoke(); return n.get_tensor(self.r)[:len(boxes)].copy(), n.get_tensor(self.m)[0].copy()

    def __call__(self, im, boxes):
        x = (np.asarray(im.resize((256, 256), 2), "f") / 255 - [.485, .456, .406]) / [.229, .224, .225]; x = x.transpose(2, 0, 1)[None]
        (r, m), (r2, m2) = self.once(x, boxes), self.once(x[..., ::-1], np.stack([1 - boxes[:, 2], boxes[:, 1], 1 - boxes[:, 0], boxes[:, 3]], 1))
        return (r + r2) / 2, (m + m2[:, ::-1]) / 2


def widths(ratio, view):
    widest = min((view[2] - view[0]) * .98, .86 * ratio, .98, .98 * ratio); return min(max(.4, .36 * ratio), widest), widest


def candidates(aspect, view):
    out = []
    for shape in SHAPES.values():
        r = shape / aspect; narrow, widest = widths(r, view)
        for size in range(4):
            w = widest + (narrow - widest) * size / 3; h = w / r
            lx, hx = max(.01, view[0] - .3 * w), min(.99, view[2] + .3 * w) - w; ly, hy = max(.01, -.3 * h), min(.99, 1 + .3 * h) - h
            out += [(x, y, x + w, y + h) for y in np.linspace(ly, hy, 5) for x in np.linspace(lx, hx, 5)]
            if widest - narrow < .01: break
    return np.array(out)


def outline(m, view):
    if m.max() < .7: return None
    on = m > .15
    def ends(c): s = c.cumsum() / c.sum(); return np.argmax(s >= .02) / 32, (np.argmax(s >= .98) + 1) / 32
    (l, r), (t, b) = ends(on.sum(0)), ends(on.sum(1)); g = np.array([l, t, r, b]); vw = view[2] - view[0]
    aimed = area(g) >= .02 and abs((l + r) / 2 - .5) < .3 * vw and abs((t + b) / 2 - .5) < .3
    return g if aimed else None


def fit(g, chosen, aspect, view, C, framing, index):
    w, h = g[2] - g[0], g[3] - g[1]
    q = np.array([max(view[0], g[0] - .2 * w), max(.01, g[1] - .2 * h), min(view[2], g[2] + .2 * w), min(.99, g[3] + .2 * h)]); best = None
    if q[2] <= q[0] or q[3] <= q[1]: return None
    def place(a, b, size, want):
        s = min(max(want - size / 2, min(b - size, a)), a) if b - a <= size else (a + b - size) / 2
        return min(max(s, .01), max(.01, .99 - size))
    for shape in SHAPES.values():
        r = shape / aspect; narrow, widest = widths(r, view); w = min(max(q[2] - q[0], (q[3] - q[1]) * r, narrow), widest); h = w / r
        x = place(q[0], q[2], w, (chosen[0] + chosen[2]) / 2); y = place(q[1], q[3], h, (chosen[1] + chosen[3]) / 2); b = np.array([x, y, x + w, y + h])
        nearest = (shared(C, b) / (area(C) + area(b) - shared(C, b))).argmax()
        if area(b) >= .95 * area(chosen) or shared(b, g) < shared(chosen, g) - .01 * area(g) or framing[nearest] < framing[index] - .5: continue
        cost = area(b) + .5 * (1 - shared(b, q) / area(q))
        if best is None or cost < best[0]: best = cost, b
    return None if best is None else best[1]


def choose(C, r, person, thing, subjects, view, new):
    t = r[:, 0] + .5 * r[:, 1] + .2 * np.log(area(C))
    if person is not None: t = t + 2 * (shared(C, person) / area(person)) ** 2       # the app has finer rules for people
    else:
        if thing is not None: i = shared(C, thing); t = t + 4 * (.5 * (i / area(thing)) ** 2 + .5 * np.minimum(1, i / area(C) / .35))
        if new: t = t - 16 * ((((C[:, 0] + C[:, 2]) / 2 - .5) / (view[2] - view[0])) ** 2 + ((C[:, 1] + C[:, 3]) / 2 - .5) ** 2)
    has = np.zeros(len(C), bool)
    for s in subjects: i = shared(C, s); has |= (i > .85 * area(s)) & (i >= .1 * area(C))
    need = np.where(has, .2, .5 if new else .7) if person is None else np.zeros(len(C)); ok = r[:, 1] >= need; k = int(t.argmax())
    if ok[k] or person is not None: return k, bool(ok[k]), need[k]
    second = np.where(has & ok)[0]
    return (int(second[t[second].argmax()]), True, .2) if len(second) else (k, False, need[k])


def main(folder):
    files = sorted(f for f in pathlib.Path(folder).iterdir() if f.suffix.lower() in (".jpg", ".jpeg", ".png", ".webp"))
    if not files: sys.exit("No JPG, PNG or WEBP photos in that folder.")
    detect, pick = Detector(ASSETS / "person_detector.tflite"), Picker(ASSETS / "frame_picker.tflite")
    print("shown = the app would draw the box by itself; worth/need; size = share of the picture; off = distance of the box's middle\n"
          "from the screen's middle, in screens; outline = the thing in the middle as the model sees it, kept = its share in the box")
    for n, f in enumerate(files, 1):
        im = ImageOps.exif_transpose(Image.open(f)).convert("RGB"); aspect = im.width / im.height
        view = (1 / 6, 0, 5 / 6, 1) if .74 < aspect < .76 else (0, 0, 1, 1); C = candidates(aspect, view); r, m = pick(im, C); found = detect(im)
        person = together([b for k, _, b in found if k == 0]); person = None if person is not None and min(person[2:] - person[:2]) >= .95 else person
        rest = [o for o in found if o[0] != 0 and o[0] not in FURNITURE]; thing = None
        if rest: main_ = max(rest, key=lambda o: o[1] * area(o[2]) ** .5)[0]; thing = together([b for k, _, b in rest if k == main_])
        subjects = [b for k, s, b in rest if s >= .5 and k not in HOUSEHOLD]; g = outline(m, view)
        print(f"\nphoto {n}: {im.width}x{im.height} person={person is not None} thing={thing is not None} middle={m.max():.2f} outline={'none' if g is None else np.round(g, 2).tolist()}")
        for name, new, close in (("0.9.17", 0, 0), ("aimed ", 1, 0), ("closer", 1, 1)):
            k, shown, need = choose(C, r, person, thing, subjects, view, new); b = C[k]
            if close and person is None and g is not None:
                closer = fit(g, b, aspect, view, C, r[:, 0], k); b = b if closer is None else closer
            off = np.hypot(((b[0] + b[2]) / 2 - .5) / (view[2] - view[0]), (b[1] + b[3]) / 2 - .5)
            kept = "" if g is None else f" kept={shared(b, g) / area(g):.2f}"
            print(f"  {name}: shown={'yes' if shown else 'no '} worth={r[k, 1]:.2f}/{need:.2f} box={np.round(b, 2).tolist()} size={area(b):.2f} off={off:.2f}{kept}")


if __name__ == "__main__":
    if len(sys.argv) != 2: sys.exit(__doc__)
    main(sys.argv[1])
