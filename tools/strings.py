"""Turns tr("English text") in the screens into string resources.

Write new screens with plain English in tr(...), then run this once: it adds the text to strings.xml and
replaces the call with stringResource(R.string.…), so the app stays easy to translate.
"""
import pathlib, re
ROOT = pathlib.Path(__file__).resolve().parent.parent / "app/src/main"
XML = ROOT / "res/values/strings.xml"
CALL = re.compile(r'\btr\("((?:[^"\\]|\\.)*)"')

def key(text, taken):
    words = re.sub(r"%\d\$[sd]", "x", text).lower().replace("'", "")
    base = "_".join(re.findall(r"[a-z0-9]+", words)[:6]) or "text"
    base = "t_" + base
    k, n = base, 2
    while k in taken and taken[k] != text:
        k, n = f"{base}_{n}", n + 1
    return k

def unescape(xml): return xml.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("\\'", "'").replace('\\"', '"')
def escape(t): return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "\\'").replace('"', '\\"')

def main():
    xml = XML.read_text()
    taken = {k: unescape(v) for k, v in re.findall(r'<string name="(t_\w+)">(.*?)</string>', xml, re.S)}
    new = {}
    for f in sorted((ROOT / "java").rglob("*.kt")):
        s = f.read_text()
        def swap(m):
            text = m[1].replace("\\$", "$").replace('\\"', '"')
            k = key(text, {**taken, **new})
            if k not in taken: new[k] = text
            return f"stringResource(R.string.{k}"
        t = CALL.sub(swap, s)
        if t == s: continue
        t = t.replace("import com.riyadm.openacr.ui.tr\n", "")
        for imp in ("androidx.compose.ui.res.stringResource", "com.riyadm.openacr.R"):
            if f"import {imp}\n" not in t:
                at = t.index("import ")
                t = t[:at] + f"import {imp}\n" + t[at:]
        f.write_text(t)
    lines = "".join(f'    <string name="{k}">{escape(v)}</string>\n' for k, v in new.items())
    XML.write_text(xml.replace("</resources>", lines + "</resources>"))
    print(len(new), "new strings")

main()
