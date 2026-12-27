"""Draws the OpenACR mark once and writes every form of it: SVGs for the web and vector drawables for Android."""
import math, pathlib
ROOT = pathlib.Path(__file__).resolve().parent.parent
RES = ROOT / "app/src/main/res"
INK, YOU, THEM, DOT, PAPER = "#15171E", "#9A97FF", "#3FD9B8", "#FF5D5D", "#FBFAF7"
C = 54.0

def p(r, deg, cx=C, cy=C):
    a = math.radians(deg)
    return cx + r * math.cos(a), cy + r * math.sin(a)

def f(*pts):
    return " ".join(f"{x:.2f},{y:.2f}" for x, y in pts)

def half(start, ro=27.0, ri=16.5, gap=11.0, tail=37.5, k=1.0):
    """Half a ring that starts round and ends in the tail of a speech bubble. start: angle where the round end sits."""
    ro, ri, tail = ro * k, ri * k, tail * k
    a0, a1 = start + gap / 2 + 9, start + 180 - gap / 2
    mid = (ro - ri) / 2
    o0, o1, i1, i0 = p(ro, a0), p(ro, a1 - 30), p(ri, a1 - 4), p(ri, a0)
    tip = p(tail, a1 + 1)
    c1, c2 = p(ro + 1.2 * k, a1 - 16), p(ro + 5 * k, a1 - 6)
    b1, b2 = p(ro + 0.5 * k, a1 + 2), p(ri + 4 * k, a1 + 1)
    return (f"M{f(o0)} A{ro:.2f},{ro:.2f} 0 0 1 {f(o1)} C{f(c1)} {f(c2)} {f(tip)} C{f(b1)} {f(b2)} {f(i1)} "
            f"A{ri:.2f},{ri:.2f} 0 0 0 {f(i0)} A{mid:.2f},{mid:.2f} 0 0 1 {f(o0)} Z")

def dot(r=7.2, k=1.0):
    r *= k
    return f"M{C - r:.2f},{C:.2f} a{r:.2f},{r:.2f} 0 1 0 {2 * r:.2f},0 a{r:.2f},{r:.2f} 0 1 0 {-2 * r:.2f},0 Z"

def svg(body, size=108, bg=None, radius=24):
    rect = f'<rect width="108" height="108" rx="{radius}" fill="{bg}"/>' if bg else ""
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" width="{size}" height="{size}">{rect}{body}</svg>\n'

def mark(k=1.0, you=YOU, them=THEM, d=DOT):
    return f'<path fill="{you}" d="{half(118, k=k)}"/><path fill="{them}" d="{half(298, k=k)}"/><path fill="{d}" d="{dot(k=k)}"/>'

def vector(paths, size=108, view=108, off=0.0):
    body = "\n".join(f'    <path android:fillColor="{c}" android:pathData="{d}"/>' for c, d in paths)
    g0, g1 = (f'  <group android:translateX="{off}" android:translateY="{off}">\n', "\n  </group>") if off else ("", "")
    return (f'<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="{size}dp" android:height="{size}dp" '
            f'android:viewportWidth="{view}" android:viewportHeight="{view}">\n{g0}{body}{g1}\n</vector>\n')

def main():
    you, them, d = half(118, k=.86), half(298, k=.86), dot(k=.86)
    (RES / "drawable").mkdir(parents=True, exist_ok=True)
    (RES / "drawable/ic_launcher_fg.xml").write_text(vector([(YOU, you), (THEM, them), (DOT, d)]))
    (RES / "drawable/ic_launcher_mono.xml").write_text(vector([("#FFFFFFFF", you), ("#FFFFFFFF", them), ("#FFFFFFFF", d)]))
    # Cropped to the mark itself, for use inside the app and in the status bar.
    big = [half(118), half(298), dot()]
    (RES / "drawable/logo.xml").write_text(vector([(YOU, big[0]), (THEM, big[1]), (DOT, big[2])], 80, 80, -14.0))
    (RES / "drawable/ic_stat.xml").write_text(vector([("#FFFFFFFF", x) for x in big], 24, 80, -14.0))
    icon = '<?xml version="1.0" encoding="utf-8"?>\n<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n    <background android:drawable="@color/ink"/>\n    <foreground android:drawable="@drawable/ic_launcher_fg"/>\n    <monochrome android:drawable="@drawable/ic_launcher_mono"/>\n</adaptive-icon>\n'
    (RES / "mipmap-anydpi-v26").mkdir(parents=True, exist_ok=True)
    for n in ("ic_launcher", "ic_launcher_round"):
        (RES / f"mipmap-anydpi-v26/{n}.xml").write_text(icon)
    b = ROOT / "brand"
    (b / "icon.svg").write_text(svg(mark(1.22), 512, INK))
    (b / "mark.svg").write_text(svg(mark(1.35), 512))
    (b / "mark-light.svg").write_text(svg(mark(1.35, you="#5B57D6", them="#0E9E83", d="#E5484D"), 512))

main()
