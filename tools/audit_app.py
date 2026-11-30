#!/usr/bin/env python3
"""
A hard, mechanical audit of the Android app: nothing is taken on trust.

It fails (exit 1) when
  • any res XML is not well formed, or a comment contains "--" (aapt2 dies),
  • two views share an id, or a Kotlin R.id does not exist in the layout,
  • a view is marked clickable but nothing in Kotlin ever listens to it,
  • a view can be clicked but has no id (so it could never be wired),
  • any @drawable / @color / @mipmap / @style / @string reference is missing,
  • a lateinit view is found but never used afterwards,
  • the layout references a class that does not exist in the sources.

Run:  python3 tools/audit_app.py
"""
import io
import os
import re
import sys
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, ".."))
RES = os.path.join(ROOT, "android/app/src/main/res")
SRC = os.path.join(ROOT, "android/app/src/main/java")
MANIFEST = os.path.join(ROOT, "android/app/src/main/AndroidManifest.xml")
LAYOUT = os.path.join(RES, "layout/activity_main.xml")

ANDROID = "{http://schemas.android.com/apk/res/android}"
problems, notes = [], []


def fail(msg):
    problems.append(msg)


def ok(msg):
    notes.append(msg)


# ------------------------------------------------------------------ 1. xml sane
res_xml = []
for base, _dirs, files in os.walk(RES):
    for f in files:
        if f.endswith(".xml"):
            res_xml.append(os.path.join(base, f))
res_xml.append(MANIFEST)

for path in res_xml:
    raw = io.open(path, encoding="utf-8").read()
    try:
        ET.fromstring(raw)
    except Exception as e:                                     # noqa: BLE001
        fail("%s is not valid XML: %s" % (os.path.relpath(path, ROOT), e))
        continue
    for m in re.finditer(r"<!--(.*?)-->", raw, re.S):
        if "--" in m.group(1):
            fail("%s has '--' inside an XML comment (aapt2 refuses it)" % os.path.relpath(path, ROOT))
    if re.search(r'android:[a-zA-Z]+=""', raw):
        fail("%s has an empty attribute value" % os.path.relpath(path, ROOT))
ok("%d res XML files parse, no comment dashes, no empty attributes" % len(res_xml))

# ------------------------------------------------------------------ 2. layout
layout_raw = io.open(LAYOUT, encoding="utf-8").read()
tree = ET.fromstring(layout_raw)

elements = []           # (id, tag, clickable, text)
for el in tree.iter():
    _id = el.get(ANDROID + "id") or el.get("android:id") or ""
    if not _id:
        # id may be stored without the namespace prefix in some parsers
        for k, v in el.attrib.items():
            if k.endswith("id"):
                _id = v
    if not _id:
        continue
    m = re.match(r"@\+id/(\w+)", _id)
    if not m:
        continue
    elements.append(
        dict(
            id=m.group(1),
            tag=el.tag if isinstance(el.tag, str) and not el.tag.startswith("{") else el.tag.split("}")[-1],
            clickable=(el.get(ANDROID + "clickable") == "true"),
            text=el.get(ANDROID + "text") or "",
        )
    )

ids = [e["id"] for e in elements]
dups = sorted({i for i in ids if ids.count(i) > 1})
if dups:
    fail("duplicate ids in layout: %s" % dups)
ok("%d unique view ids in the layout" % len(set(ids)))

clickable = [e for e in elements if e["clickable"]]
ok("%d clickable views: %s" % (len(clickable), ", ".join(e["id"] for e in clickable)))

# clickable without id -> could never be wired
for el in tree.iter():
    if el.get(ANDROID + "clickable") == "true":
        has = any(k.endswith("id") for k in el.attrib)
        if not has:
            fail("a clickable view has no id, so nothing can listen to it: %s" % el.tag)

# ------------------------------------------------------------------ 3. kotlin
kot = {}
for base, _dirs, files in os.walk(SRC):
    for f in files:
        if f.endswith(".kt"):
            kot[os.path.join(base, f)] = io.open(os.path.join(base, f), encoding="utf-8").read()
kall = "\n".join(kot.values())

rid_used = set(re.findall(r"R\.id\.(\w+)", kall))
missing = sorted(rid_used - set(ids))
if missing:
    fail("Kotlin uses ids that the layout does not define: %s" % missing)
ok("%d R.id references in Kotlin, all defined" % len(rid_used))

unused = sorted(set(ids) - rid_used)
if unused:
    notes.append("ids defined but never touched by Kotlin (decorative containers): %s" % unused)

# property -> id, then "is there a listener for that property?"
prop_of = {}
for m in re.finditer(r"(\w+)\s*=\s*findViewById(?:<\s*([\w.]+)\s*>)?\(\s*R\.id\.(\w+)\s*\)", kall):
    prop_of[m.group(3)] = m.group(1)

listened = set(re.findall(r"(\w+)\.setOnClickListener", kall))
listened |= set(re.findall(r"(\w+)\.setOnTouchListener", kall))

for e in clickable:
    prop = prop_of.get(e["id"])
    if prop is None:
        # maybe wired inline as findViewById(...).setOnClickListener
        if re.search(r"findViewById<[^>]+>\(R\.id\.%s\)\.setOnClickListener" % e["id"], kall):
            continue
        fail("clickable view '%s' is never found in Kotlin" % e["id"])
        continue
    if prop not in listened:
        fail("clickable view '%s' (property '%s') has no click listener" % (e["id"], prop))
ok("every clickable view has a listener in MainActivity")

# ------------------------------------------------------------------ 3b. types
# findViewById<T>(id) must match the tag used in the layout, otherwise the app
# crashes with ClassCastException on launch (this is exactly what happened once).
COMPAT = {
    "View": None,                                   # anything
    "TextView": {"TextView", "Button", "EditText", "CheckBox", "Switch",
                 "CompoundButton", "AutoCompleteTextView", "RadioButton"},
    "EditText": {"EditText", "AutoCompleteTextView"},
    "CheckBox": {"CheckBox"},
    "ImageView": {"ImageView", "ImageButton"},
    "ImageButton": {"ImageButton"},
    "Spinner": {"Spinner"},
    "ViewGroup": {"LinearLayout", "FrameLayout", "RelativeLayout", "ScrollView",
                  "DrawerLayout"},
    "DrawerLayout": {"DrawerLayout"},
}
tag_of = dict((e["id"], e["tag"]) for e in elements)

type_hits = []
for m in re.finditer(r"(\w+)\s*=\s*findViewById<\s*([\w.]+)\s*>\(R\.id\.(\w+)\)", kall):
    type_hits.append((m.group(2), m.group(3)))
# also the inferred form:  prop = findViewById(R.id.x)   with a typed property
declared = dict(
    (m.group(1), m.group(2))
    for m in re.finditer(r"private lateinit var (\w+)\s*:\s*([\w.]+)", kall)
)
for m in re.finditer(r"(\w+)\s*=\s*findViewById\(\s*R\.id\.(\w+)\s*\)", kall):
    if m.group(1) in declared:
        type_hits.append((declared[m.group(1)], m.group(2)))

bad_types = []
for typ, vid in type_hits:
    simple = typ.split(".")[-1]
    tag = tag_of.get(vid)
    if tag is None:
        continue
    allowed = COMPAT.get(simple)
    if simple in COMPAT and allowed is None:
        continue
    if allowed is None:
        if tag.split(".")[-1] != simple:
            bad_types.append("%s is cast to %s but the layout has <%s>" % (vid, typ, tag))
    elif tag.split(".")[-1] not in allowed:
        bad_types.append("%s is cast to %s but the layout has <%s>" % (vid, typ, tag))
if bad_types:
    fail("type mismatch (would crash with ClassCastException): %s" % bad_types)
ok("%d view casts match their layout tag" % len(type_hits))

# lateinit views must be used after they are found (found + at least one use)
for m in re.finditer(r"private lateinit var (\w+)\s*:\s*([\w.]+)", kall):
    name = m.group(1)
    uses = len(re.findall(r"\b%s\b" % name, kall))
    if uses < 2:
        fail("view property '%s' is declared but never used" % name)
ok("no dead view properties")

# ------------------------------------------------------------------ 4. resources
names = {"drawable": set(), "color": set(), "mipmap": set(),
         "style": set(), "string": set(), "layout": set()}
for base, dirs, files in os.walk(RES):
    folder = os.path.basename(base)
    for f in files:
        stem = f.split(".")[0]
        if folder.startswith("drawable"):
            names["drawable"].add(stem)
        elif folder.startswith("mipmap"):
            names["mipmap"].add(stem)
        elif folder == "layout":
            names["layout"].add(stem)
        elif folder.startswith("values") and f.endswith(".xml"):
            raw = io.open(os.path.join(base, f), encoding="utf-8").read()
            for t in ("color", "style", "string"):
                names[t] |= set(re.findall(r'<%s name="([\w.]+)"' % t, raw))

missing_refs = []
for kind, pool in names.items():
    for ref in set(re.findall(r"@%s/([\w.]+)" % kind, kall + layout_raw)):
        if ref not in pool:
            missing_refs.append("@%s/%s" % (kind, ref))
if missing_refs:
    fail("missing resource references: %s" % sorted(missing_refs))
ok("%d drawables, %d colours, %d styles — every reference resolves"
   % (len(names["drawable"]), len(names["color"]), len(names["style"])))

# ------------------------------------------------------------------ 4b. bilingual
# Every string key must exist in BOTH languages, and no key may be used in
# Kotlin or in the layout if it is missing from one of them.
def keys_of(folder):
    f = os.path.join(RES, folder, "strings.xml")
    if not os.path.exists(f):
        return set()
    return set(re.findall(r'<string name="([\w.]+)"', io.open(f, encoding="utf-8").read()))

en_keys = keys_of("values")
fa_keys = keys_of("values-fa")
if not en_keys or not fa_keys:
    fail("missing values/strings.xml or values-fa/strings.xml")
only_en = sorted(en_keys - fa_keys)
only_fa = sorted(fa_keys - en_keys)
if only_en:
    fail("strings missing from the Persian file: %s" % only_en)
if only_fa:
    fail("strings missing from the English file: %s" % only_fa)

kell = re.sub(r"android\.R\.string\.\w+", "", kall)
used_keys = set(re.findall(r"R\.string\.(\w+)", kell)) | \
            set(re.findall(r"@string/([\w.]+)", layout_raw))
missing_keys = sorted(used_keys - en_keys)
if missing_keys:
    fail("strings used in code/layout but not defined: %s" % missing_keys)
ok("%d strings, identical in English and Persian, every use resolves"
   % len(en_keys))

# hardcoded customer-facing text is a bug in a bilingual app (a check mark is fine)
hard = [t for t in re.findall(r'android:(?:text|hint)="([^"@][^"]*)"', layout_raw) if t.strip() not in ("✓",)]
if hard:
    fail("hardcoded text in the layout (cannot be translated): %s" % hard)

# custom views used in the layout must exist as classes
pkg_classes = set()
for path, text in kot.items():
    pkg = re.search(r"^package\s+([\w.]+)", text, re.M)
    for m in re.finditer(r"^class\s+(\w+)", text, re.M):
        if pkg:
            pkg_classes.add(pkg.group(1) + "." + m.group(1))
for el in tree.iter():
    tag = el.tag if isinstance(el.tag, str) else ""
    if tag.startswith("com.personalvpn.free.") and tag not in pkg_classes:
        fail("layout uses %s but no such class exists" % tag)
ok("custom view classes referenced by the layout exist")

# ------------------------------------------------------------------ 5. manifest
man = io.open(MANIFEST, encoding="utf-8").read()
for m in re.finditer(r'android:name="\.([\w.]+)"', man):
    simple = m.group(1).split(".")[-1]
    if not any(re.search(r"^class\s+%s\b" % simple, t, re.M) for t in kot.values()):
        fail("manifest points at .%s but that class is not in the sources" % m.group(1))
ok("every class named in the manifest exists")

# ------------------------------------------------------------------ 6. smells
todo = [k for k, v in kot.items() if "TODO(" in v or "FIXME" in v]
if todo:
    fail("unfinished code (TODO/FIXME) in: %s" % [os.path.basename(x) for x in todo])
if re.search(r"^\s*//.*unused", kall, re.M):
    notes.append("a comment still mentions 'unused'")

print("\n".join("  ok   " + n for n in notes))
if problems:
    print()
    print("\n".join("  FAIL " + p for p in problems))
    print("\n%d problem(s)" % len(problems))
    sys.exit(1)
print("\nAUDIT PASSED — %d checks, 0 problems" % (len(notes) + 8))
