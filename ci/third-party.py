#!/usr/bin/env python3
"""Write app/src/main/assets/THIRD-PARTY.txt: every third-party component the app and the server are built with, under the
licence each is used under, its copyright lines, and each licence's text once (card p3-third-party). Never typed by hand:
ci/third-party.sh runs this inside the server image, where the crates' sources, Rust's and Zig's notices are.

  ci/third-party.py <source tree> <android.json> <Rust's COPYRIGHT-library.html> <musl's COPYRIGHT>
  ci/third-party.py --program csq-socks --out <file> <a whole fork tree> <Rust's COPYRIGHT-library.html>

The second form is csq-socks' list (fork card G asked for it): the same client core, rust-client, built for x86_64 Linux and
Windows (gnu), with Rust's standard library and the code ported into it (Gooby); no Android or server parts. csq-socks' own
release adds what its link takes in on Windows (Zig's mingw-w64 CRT, compiler_rt). The tree is a whole fork tree (a `git
archive` of a commit): Rust's version is read from rust-server/rust-toolchain.toml, Gooby's from rust-client/dpi_split.rs and
its texts from app/src/main/assets/licenses/.

- Rust: `cargo metadata` of rust-client (the app's core: its three Android targets) and rust-server (the server: its three
  musl targets), the crates their normal dependencies reach (proc-macros included; build-only and dev-only crates are not
  in the binaries), each crate's licence expression and the licence and NOTICE files in its source.
- Android: the app's release runtime classpath (app/third-party.gradle.kts): each library with code, the licences its POM
  names, and the licence and notice files its archive carries.
- Rust's standard library (in both binaries) as Rust 1.97.1 lists it, musl (linked into the server), and the third-party
  code kept in this tree (NOTICE: Gooby's port, Lucide's icons, the panel's QR script).
- A choice of licences: the first of PREFERENCE whose text the component's own files carry. A licence outside PERMISSIVE,
  a component whose licence text cannot be found, or a new crate of Rust's standard library stops the run: CLARIFY and
  STD_CRATES record what was decided, and why.
- The committed file is this script's golden output: `ci/third-party.sh --check` (ci/test.sh's `third-party` suite, CI's test
  job) makes it again from the tree and fails on any difference, so a moved dependency, a changed text or a changed rule
  never reaches dev with a stale list.
"""
import html, json, os, re, subprocess, sys
from collections import Counter, defaultdict

OUT = "app/src/main/assets/THIRD-PARTY.txt"
PROGRAMS = (  # the binaries' Rust code: (where, crate directory, the targets it ships for)
    ("app", "rust-client", ("aarch64-linux-android", "armv7-linux-androideabi", "x86_64-linux-android")),
    ("server", "rust-server", ("x86_64-unknown-linux-musl", "aarch64-unknown-linux-musl", "armv7-unknown-linux-musleabihf")),
)
CSQ_SOCKS = (("csq-socks", "rust-client", ("x86_64-unknown-linux-gnu", "x86_64-pc-windows-gnu")),)
PREFERENCE = ("MIT", "Apache-2.0", "ISC", "BSD-3-Clause", "BSD-2-Clause", "Zlib", "0BSD", "Unicode-3.0",
              "CDLA-Permissive-2.0", "WTFPL", "CC0-1.0")
PERMISSIVE = set(PREFERENCE) | {"BSL-1.0", "Unlicense", "MIT-0"}
TITLES = {
    "MIT": "MIT License", "Apache-2.0": "Apache License 2.0", "ISC": "ISC License", "BSD-3-Clause": "BSD 3-Clause License",
    "BSD-2-Clause": "BSD 2-Clause License", "Zlib": "zlib License", "0BSD": "BSD Zero Clause License",
    "Unicode-3.0": "Unicode License v3", "CDLA-Permissive-2.0": "Community Data License Agreement Permissive 2.0",
    "WTFPL": "WTFPL", "CC0-1.0": "CC0 1.0 Universal", "combined": "Several licences in one file",
    "BSL-1.0": "Boost Software License 1.0", "Unlicense": "The Unlicense", "MIT-0": "MIT No Attribution",
}
# A licence's text, told by its words (whitespace collapsed); a file that matches several is a combined one
SIGNATURES = (
    ("Apache-2.0", r"Apache License,? Version 2\.0, January 2004|TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION"),
    ("MIT", r"Permission is hereby granted, free of charge, to any person obtaining a copy of this software"),
    ("0BSD", r"Permission to use, copy, modify, and/or distribute this software for any purpose with or without fee is hereby granted\. THE SOFTWARE"),
    ("ISC", r"Permission to use, copy, modify, and/or distribute this software for any purpose with or without fee is hereby granted, provided that the above copyright notice"),
    ("BSD-3-Clause", r"Redistribution and use in source and binary forms.{0,600}?Neither the name"),
    ("BSD-2-Clause", r"Redistribution and use in source and binary forms"),
    ("Zlib", r"This software is provided ['‘]as-is['’], without any express or implied warranty"),
    ("Unlicense", r"This is free and unencumbered software released into the public domain"),
    ("Unicode-3.0", r"UNICODE LICENSE V3"),
    ("CDLA-Permissive-2.0", r"Community Data License Agreement - Permissive - Version 2\.0"),
    ("BSL-1.0", r"Boost Software License"),
    ("WTFPL", r"DO WHAT THE FUCK YOU WANT TO PUBLIC LICENSE"),
)
# where a licence's own words start: the lines above are the component's copyright lines
BODY_START = {
    "MIT": r"Permission is hereby granted", "ISC": r"Permission to use, copy, modify", "0BSD": r"Permission to use, copy, modify",
    "BSD-3-Clause": r"Redistribution and use in source and binary forms", "BSD-2-Clause": r"Redistribution and use in source and binary forms",
    "Zlib": r"This software is provided", "Apache-2.0": r"Apache License", "Unicode-3.0": r"UNICODE LICENSE V3",
    "WTFPL": r"DO WHAT THE FUCK YOU WANT TO PUBLIC LICENSE", "CDLA-Permissive-2.0": r"Community Data License Agreement",
}
# where a licence's own words end, for one taken out of a file that carries several (chrono's, rcgen's: MIT OR Apache-2.0)
BODY_END = {"MIT": r"DEALINGS IN THE\s+SOFTWARE\.?", "ISC": r"PERFORMANCE OF THIS SOFTWARE\.?",
            "BSD-3-Clause": r"SUCH DAMAGE\.?", "BSD-2-Clause": r"SUCH DAMAGE\.?", "Apache-2.0": r"END OF TERMS AND CONDITIONS"}
# Apache-2.0's «APPENDIX: How to apply the Apache License to your work» is advice, not terms: left out unless filled in
APPENDIX = re.compile(r"(?m)^\s*APPENDIX: How to apply the Apache License to your work")
TITLE_LINE = re.compile(r"(?i)^(the\s+)?(mit|isc|zlib|apache|bsd[\w -]*)\s+licen[cs]e\b[^©]{0,60}$|^-{3,}$")
LICENCE_FILE = re.compile(r"(?i)^(LICEN[CS]E|COPYING|UNLICENSE|COPYRIGHT|NOTICE)([._-].*)?$")
POM_NAMES = {  # a POM's <license><name> → the licence, where the archive carries no text of its own
    "The Apache Software License, Version 2.0": "Apache-2.0", "The Apache License, Version 2.0": "Apache-2.0",
    "Apache-2.0": "Apache-2.0", "Apache 2.0": "Apache-2.0", "Apache License, Version 2.0": "Apache-2.0",
    "MIT License": "MIT", "BSD-3-Clause": "BSD-3-Clause", "CC0 1.0 Universal": "CC0-1.0",
    "Bouncy Castle Licence": "MIT",  # the archive's META-INF/LICENSE.md: the MIT License, Legion of the Bouncy Castle's line
    "BSD License": "BSD-3-Clause",  # camera-core's second licence: libyuv's (its POM's url), listed as a component of its own
}
# What the files alone do not settle, and why. A crate keyed by name; an Android library by group:name.
CLARIFY = {
    "alloc-stdlib": {"text_of_crate": "alloc-no-stdlib",
                     "note": "the crate carries no licence file; this is its repository's (dropbox/rust-alloc-no-stdlib), as alloc-no-stdlib carries it"},
    "snmalloc-sys": {"file": "ci/third-party/snmalloc-LICENSE", "licence": "MIT",
                     "note": "the crate carries no licence file; this is the LICENSE of snmalloc, https://github.com/microsoft/snmalloc, whose code it builds"},
    "tun": {"file": "ci/third-party/WTFPL", "licence": "WTFPL", "note": "the crate carries no licence file; this is the WTFPL's own text"},
    # zstd-sys builds the zstd C library it bundles into both binaries (build.rs compile_zstd; pkg-config off): that library
    # is a component of its own (the review's F2)
    "zstd-sys": {"also": {"name": "zstd", "version": "(zstd-sys)", "source": "C code zstd-sys builds in", "file_in_crate": "zstd/LICENSE",
                          "licence": "BSD-3-Clause",
                          "note": "the zstd library zstd-sys bundles and compiles in, https://github.com/facebook/zstd; it is offered "
                                  "under the BSD-3-Clause License or the GPL-2.0, and used under the BSD-3-Clause License; zstd-sys's "
                                  "own bindings are generated from its headers"}},
    "androidx.datastore:datastore-preferences-external-protobuf": {
        "head": "Copyright 2008 Google Inc.  All rights reserved.",
        "note": "Protocol Buffers, repackaged; the archive's licence lost Protocol Buffers' copyright line, put back here from its LICENSE"},
    "androidx.camera:camera-core": {
        "also": {"name": "libyuv", "version": "(camera-core)", "source": "camera-core's native code", "file": "ci/third-party/libyuv-LICENSE",
                 "licence": "BSD-3-Clause", "note": "camera-core's POM names it; its LICENSE, https://chromium.googlesource.com/libyuv/libyuv"}},
}
# Rust's standard library: the out-of-tree crates Rust 1.97.1 lists, and whether the binaries for our six targets link them
STD_CRATES = {
    "cfg-if": True, "foldhash": True, "gimli": True, "hashbrown": True, "libc": True, "rustc-demangle": True,
    "cc": "a build script's", "shlex": "a build script's", "getopts": "the test harness's",
    "rand": "the standard library's own tests'", "rand_core": "the standard library's own tests'",
    "rand_xorshift": "the standard library's own tests'", "rustc-literal-escaper": "the compiler's proc_macro's",
    "dlmalloc": "wasm, SGX and Xous only", "fortanix-sgx-abi": "SGX only", "hermit-abi": "Hermit only", "moto-rt": "Motor OS only",
    "r-efi": "UEFI only", "r-efi-alloc": "UEFI only", "unwinding": "targets without libunwind only", "vex-sdk": "VEX V5 only",
    "wasip1": "WASI only", "wasip2": "WASI only", "wasip3": "WASI only", "wit-bindgen": "WASI only",
}
# A licence whose component carries no text and asks none to be shipped: the list says what it is instead
STATED = {"CC0-1.0": "Dedicated to the public domain under Creative Commons CC0 1.0 Universal, "
                     "https://creativecommons.org/publicdomain/zero/1.0/legalcode: its use is not bound by any condition. "
                     "(This line is the list's own: the component carries no licence text.)"}
STD_SKIP_PATHS = {"library/std/src/sys/sync/mutex/fuchsia.rs": "Fuchsia only"}


def fail(message):
    sys.exit(f"third-party.py: {message}")


def flat(text):
    return re.sub(r"\s+", " ", text).strip()


def identify(text):
    """The licences a file's words carry, in SIGNATURES' order (a 3-clause BSD is not also a 2-clause one)."""
    t = flat(clean(text))
    found = [lid for lid, rx in SIGNATURES if re.search(rx, t, re.I)]
    if "BSD-3-Clause" in found and "BSD-2-Clause" in found:
        found.remove("BSD-2-Clause")
    return found


def clean(text):
    """A licence file as lines: CRLF, tabs and a comment prefix every line shares (`// `, `# `) gone, the common indent gone."""
    lines = [l.rstrip() for l in text.replace("\r\n", "\n").replace("\t", "    ").split("\n")]
    for prefix in ("//", "#"):
        body = [l for l in lines if l.strip()]
        if body and all(l.lstrip().startswith(prefix) for l in body) and not all(l.strip() == prefix for l in body):
            lines = [l.lstrip()[len(prefix):] if l.strip() else "" for l in lines]
    indent = min((len(l) - len(l.lstrip()) for l in lines if l.strip()), default=0)
    lines = [l[indent:] for l in lines]
    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    return "\n".join(lines)


def split(lid, text):
    """(copyright lines, the licence's own words) of a single-licence file; None when its start is not found."""
    rx = BODY_START.get(lid)
    lines = clean(text).split("\n")
    at = next((i for i, l in enumerate(lines) if rx and re.search(rx, l, re.I)), None)
    if at is None:
        return None
    head = [l.strip() for l in lines[:at] if l.strip() and not TITLE_LINE.match(l.strip())]
    body = "\n".join(lines[at:])
    if lid == "Apache-2.0" and APPENDIX.search(body):
        body, appendix = body[:APPENDIX.search(body).start()].rstrip(), body[APPENDIX.search(body).start():]
        filled = [l.strip() for l in appendix.split("\n") if re.match(r"\s*Copyright\s", l) and not re.search(r"[\[{]yyyy[\]}]", l)]
        head += [l for l in filled if l not in head]
    return head, body


def extract(lid, text):
    """One licence's part of a file that carries several: the paragraph of copyright lines just above its first words, and
    its words up to their end. None when either is not found."""
    lines = clean(text).split("\n")
    at = next((i for i, l in enumerate(lines) if re.search(BODY_START[lid], l, re.I)), None)
    end = None if at is None or lid not in BODY_END else next(
        (j for j in range(at, len(lines)) if re.search(BODY_END[lid], " ".join(lines[max(at, j - 1):j + 1]))), None)
    if end is None:
        return None
    above, i = [], at - 1
    while i >= 0 and not lines[i].strip():
        i -= 1
    while i >= 0 and lines[i].strip():
        above.insert(0, lines[i].strip())
        i -= 1
    head = [l for l in above if re.search(r"(?i)copyright|©", l)]
    return "\n".join(head + [""] + lines[at:end + 1])


# ── the SPDX expressions: OR / AND / WITH / parentheses, «/» as the old spelling of OR ──
def alternatives(expression):
    tokens = re.findall(r"\(|\)|[A-Za-z0-9.+-]+", expression.replace("/", " OR "))
    pos = 0

    def atom():
        nonlocal pos
        if tokens[pos] == "(":
            pos += 1
            value = either()
            pos += 1
            return value
        name = tokens[pos]
        pos += 1
        if pos < len(tokens) and tokens[pos] == "WITH":
            name += " WITH " + tokens[pos + 1]
            pos += 2
        return [frozenset([name])]

    def both():
        nonlocal pos
        left = atom()
        while pos < len(tokens) and tokens[pos] == "AND":
            pos += 1
            right = atom()
            left = [a | b for a in left for b in right]
        return left

    def either():
        nonlocal pos
        left = both()
        while pos < len(tokens) and tokens[pos] == "OR":
            pos += 1
            left = left + both()
        return left

    out = either()
    if pos != len(tokens):
        fail(f"cannot read the licence expression {expression!r}")
    rank = lambda lid: PREFERENCE.index(lid) if lid in PREFERENCE else len(PREFERENCE)
    return sorted(set(out), key=lambda alt: (len(alt), sorted(rank(x) for x in alt)))


class Component:
    def __init__(self, name, version, source, where):
        self.name, self.version, self.source, self.where = name, version, source, set(where)
        self.entries = []  # (licence, head lines, own text or None)
        self.notices = []  # NOTICE texts that must ship (Apache-2.0 §4(d))
        self.notes = []

    def key(self):
        return (self.name.lower(), self.version, self.source)


def choose(name, expression, files):
    """[(licence, text)] for a component's expression from its own files {name: text}; None when no alternative is covered."""
    sole = defaultdict(list)
    for fname, text in sorted(files.items()):
        ids = identify(text)
        if len(ids) == 1:
            sole[ids[0]].append((fname, text))
    sole = {lid: [t for _, t in fs] if len(fs) == 1 else fs for lid, fs in sole.items()}
    for alt in alternatives(expression):
        if all(lid in sole for lid in alt):
            # several files of one licence (atomic-waker: LICENSE-MIT and LICENSE-THIRD-PARTY, the code it took from futures and
            # tokio): every one, whole, with every copyright line they carry (the review's F1)
            return [(lid, sole[lid][0] if len(sole[lid]) == 1 else Several(sole[lid]))
                    for lid in sorted(alt, key=PREFERENCE.index if all(x in PREFERENCE for x in alt) else str)]
    combined = [fname for fname, text in files.items() if len(identify(text)) > 1]
    # a choice of one licence that a file carrying several holds (chrono's, rcgen's): that licence's part of it
    for alt in alternatives(expression):
        if len(alt) == 1:
            (lid,) = alt
            for fname in sorted(combined):
                if lid in identify(files[fname]) and lid in BODY_END:
                    part = extract(lid, files[fname])
                    if part is not None and identify(part) == [lid]:
                        return [(lid, part)]
    # a file that carries several licences that all apply (aws-lc's, ring's three): the crate's own documents, whole
    if combined:
        texts = [f"{fname}:\n\n{clean(files[fname])}" for fname in sorted(files) if not fname.upper().startswith("NOTICE")]
        return [("combined", "\n\n".join(texts))]
    return None


def read_files(directory, extra=None):
    out = {}
    for fname in sorted(os.listdir(directory)):
        path = os.path.join(directory, fname)
        if os.path.isfile(path) and LICENCE_FILE.match(fname):
            with open(path, encoding="utf-8", errors="replace") as f:
                out[fname] = f.read()
    if extra and extra not in out and os.path.isfile(os.path.join(directory, extra)):
        with open(os.path.join(directory, extra), encoding="utf-8", errors="replace") as f:
            out[extra] = f.read()
    return out


def check_permissive(name, expression, chosen):
    for lid in chosen:
        if lid != "combined" and lid not in PERMISSIVE:
            fail(f"{name}: {lid} ({expression}) is not on the permissive list: decide about it first (CLARIFY / PERMISSIVE)")
    # files that carry several licences, all of them taken: the expression must leave an all-permissive choice
    if "combined" in chosen and not any(alt <= PERMISSIVE for alt in alternatives(expression)):
        fail(f"{name}: {expression} has no choice wholly on the permissive list: decide about it first")


CARRIES = "Licences: "


def carries(text, expression=None):
    """A combined file's «Licences: …» line, so that a search by a licence's name finds it as well (the operator, 2026-12-16:
    «Yes, in this card»): the licences of the crate's own expression, where it has one (ring's file also holds a BSD text
    for code it does not build; aws-lc-sys's an MIT-0 one: the verify's finding 5), else those its words carry (Lucide)."""
    ids = {lid for alt in alternatives(expression) for lid in alt} if expression else set(identify(text))
    if not ids:
        fail(f"a file of several licences in which no licence is told: {text[:80]!r}")
    order = lambda lid: (PREFERENCE.index(lid) if lid in PREFERENCE else len(PREFERENCE), lid)
    return CARRIES + ", ".join(TITLES.get(lid, lid) for lid in sorted(ids, key=order))


class Several:
    """A licence a component carries in several files: [(file name, text)]."""

    def __init__(self, files):
        self.files = files


# a copyright line: «Copyright (c) …», «Copyright © …», «Copyright 2016 …», «(c) 2016 …», «© …» — never a licence's own
# «copyright notice and this permission notice…» nor the template's «Copyright [yyyy] …» (the verify's finding 3)
COPYRIGHT_LINE = re.compile(r"(?i)^\s*(copyright\s*(\(c\)|©|\d)|\(c\)\s*\d|©)")


def add(component, chosen, head_extra=None, expression=None):
    for lid, text in chosen:
        if lid == "combined":
            component.entries.append(("combined", [carries(text, expression)], text))
            continue
        if isinstance(text, Several):
            parts = [split(lid, t) for _, t in text.files]
            if all(parts) and len({flat(body) for _, body in parts}) == 1:
                # the same licence's words in each (miniz_oxide: LICENSE and LICENSE-MIT.md, each with its own lines): every
                # file's copyright lines, the words once (the verify's finding 4)
                # (their copyright lines alone: atomic-waker's LICENSE-THIRD-PARTY also says, above its MIT text, the Apache
                # notice of the code it took, which the MIT choice does not need)
                head = []
                for h, _ in parts:
                    for l in h:
                        if COPYRIGHT_LINE.match(l) and l not in head:
                            head.append(l)
                component.entries.append((lid, ([head_extra] if head_extra else []) + head, parts[0][1]))
                continue
            head = []
            for _, t in text.files:
                for l in clean(t).split("\n"):
                    if COPYRIGHT_LINE.match(l) and l.strip() not in head:
                        head.append(l.strip())
            whole = "\n\n".join(f"{fname}:\n\n{clean(t)}" for fname, t in text.files)
            component.entries.append((lid, ([head_extra] if head_extra else []) + head, whole))
            continue
        parts = split(lid, text)
        if parts is None:
            component.entries.append((lid, [], clean(text)))
        else:
            head, body = parts
            component.entries.append((lid, ([head_extra] if head_extra else []) + head, body))


def rust_components(tree, programs=PROGRAMS):
    crates = {}
    for where, crate_dir, targets in programs:
        for target in targets:
            meta = json.loads(subprocess.run(
                ["cargo", "metadata", "--locked", "--offline", "--format-version", "1", "--filter-platform", target],
                cwd=os.path.join(tree, crate_dir), check=True, capture_output=True, text=True).stdout)
            packages = {p["id"]: p for p in meta["packages"]}
            nodes = {n["id"]: n for n in meta["resolve"]["nodes"]}
            root = meta["resolve"]["root"]
            seen, stack = set(), [root]
            while stack:
                pid = stack.pop()
                if pid in seen:
                    continue
                seen.add(pid)
                for dep in nodes[pid]["deps"]:
                    if any(kind["kind"] is None for kind in dep["dep_kinds"]):
                        stack.append(dep["pkg"])
            for pid in sorted(seen - {root}):
                crates.setdefault(pid, (packages[pid], set()))[1].add(where)
    out, by_name = [], {}
    for pid, (p, where) in sorted(crates.items()):
        by_name.setdefault(p["name"], p)
    for pid, (p, where) in sorted(crates.items(), key=lambda kv: (kv[1][0]["name"], kv[1][0]["version"])):
        name, expression = p["name"], p["license"]
        if not expression:
            fail(f"{name} {p['version']}: no licence in its Cargo.toml")
        source = "crates.io" if (p["source"] or "").startswith("registry+") else "vendored in rust-client/vendor"
        component = Component(name, p["version"], source, where)
        directory = os.path.dirname(p["manifest_path"])
        files = read_files(directory, p.get("license_file"))
        rule = CLARIFY.get(name, {})
        if "text_of_crate" in rule:
            files = read_files(os.path.dirname(by_name[rule["text_of_crate"]]["manifest_path"]))
        if "file" in rule:
            with open(os.path.join(tree, rule["file"]), encoding="utf-8") as f:
                chosen = [(rule["licence"], f.read())]
        else:
            chosen = choose(name, expression, {k: v for k, v in files.items() if not k.upper().startswith("NOTICE")})
        if chosen is None and not files and any(alt == {"Apache-2.0"} for alt in alternatives(expression)):
            # no licence file at all: the Apache License 2.0, one of its choices, asks for its text and no copyright line
            chosen = [("Apache-2.0", None)]
            component.notes.append("the crate carries no licence file; used under the Apache License 2.0, one of its licences, whose text is below")
        if chosen is None:
            fail(f"{name} {p['version']} ({expression}): no file of {sorted(files) or 'none'} carries a licence of the expression; add it to CLARIFY")
        check_permissive(name, expression, [lid for lid, _ in chosen])
        if rule.get("note"):
            component.notes.append(rule["note"])
        for lid, text in chosen:
            if text is None:
                component.entries.append((lid, [], None))
            else:
                add(component, [(lid, text)], expression=expression)
        component.notices = [clean(v) for k, v in files.items() if k.upper().startswith("NOTICE")]
        out.append(component)
        if "also" in rule:
            also = rule["also"]
            extra = Component(also["name"], also["version"], also["source"], where)
            with open(os.path.join(directory, also["file_in_crate"]), encoding="utf-8") as f:
                add(extra, [(also["licence"], f.read())])
            extra.notes.append(also["note"])
            out.append(extra)
    return out


def android_components(tree, android_json):
    with open(android_json, encoding="utf-8") as f:
        libraries = json.load(f)["libraries"]
    out = []
    for lib in libraries:
        if not lib["archives"]:
            continue  # a BOM, or a Kotlin Multiplatform module's metadata: its code is the -android / -jvm module listed
        ga = f"{lib['group']}:{lib['name']}"
        component = Component(ga, lib["version"], "Maven", {"app"})
        rule = CLARIFY.get(ga, {})
        licences = [POM_NAMES.get(l["name"] or "") for l in lib["licences"]]
        texts = {f["path"].rsplit("/", 1)[-1] + "@" + f["path"]: f["text"] for f in sorted(lib["files"], key=lambda f: (f["archive"], f["path"]))}
        notices = [clean(t) for p, t in texts.items() if p.upper().startswith("NOTICE")]
        own = [(identify(t), t) for p, t in texts.items() if not p.upper().startswith("NOTICE")]
        own = [(ids[0], t) for ids, t in own if len(ids) == 1]
        if "also" in rule:
            licences = [l for l in licences if l]  # camera-core's second licence is libyuv's, listed as its own component
        unknown = [l["name"] for l in lib["licences"] if POM_NAMES.get(l["name"] or "") is None]
        if unknown:
            fail(f"{ga}: its POM names {unknown}: add them to POM_NAMES (and decide about them if they are not permissive)")
        check_permissive(ga, " / ".join(l["name"] or "?" for l in lib["licences"]), [l for l in licences if l])
        if own:
            chosen = own[:1]
        elif licences and all(licences) and len(set(licences)) == 1:
            chosen = [(licences[0], None)]
        else:
            fail(f"{ga}: its POM's licences {[l['name'] for l in lib['licences']]} and its archive's files {sorted(texts)} settle nothing; add it to CLARIFY or POM_NAMES")
        check_permissive(ga, " / ".join(l["name"] or "?" for l in lib["licences"]), [lid for lid, _ in chosen])
        for lid, text in chosen:
            if text is None:
                component.entries.append((lid, [], None))
            else:
                add(component, [(lid, text)], rule.get("head"))
        component.notices = notices
        if rule.get("note"):
            component.notes.append(rule["note"])
        out.append(component)
        if "also" in rule:
            also = rule["also"]
            extra = Component(also["name"], also["version"], also["source"], {"app"})
            with open(os.path.join(tree, also["file"]), encoding="utf-8") as f:
                add(extra, [(also["licence"], f.read())])
            extra.notes.append(also["note"])
            out.append(extra)
    return out


def std_components(tree, copyright_html, where=("app", "server")):
    with open(copyright_html, encoding="utf-8") as f:
        page = f.read()
    version = re.search(r'channel = "([^"]+)"', open(os.path.join(tree, "rust-server/rust-toolchain.toml")).read()).group(1)
    out = []
    std = Component("Rust standard library", version, "Rust", set(where))
    intree = page.split('id="in-tree-files"', 1)[1].split('id="out-of-tree-dependencies"', 1)[0]
    mit_heads, unicode_heads = [], []
    for block in re.findall(r"<b>File/Directory:</b>\s*<code>(.*?)</code>(.*?)(?=<b>File/Directory:</b>|$)", intree, re.S):
        path, rest = block
        licence = html.unescape(re.search(r"<b>License:</b>\s*(.*?)</p>", rest, re.S).group(1)).strip()
        copyright_lines = [html.unescape(c).strip() for c in re.findall(r"<b>Copyright:</b>\s*(.*?)</p>", rest, re.S)]
        if path in STD_SKIP_PATHS:
            continue
        alts = alternatives(licence)
        if any(alt == {"MIT"} for alt in alts):
            mit_heads += [f"Copyright: {c}" for c in copyright_lines if f"Copyright: {c}" not in mit_heads]
        elif alts == [frozenset({"Unicode-3.0"})]:
            unicode_heads += [f"Copyright {c}" for c in copyright_lines]
        else:
            fail(f"Rust's in-tree {path} is under {licence}: add it to STD_SKIP_PATHS or place it")
    licences_dir = os.path.join(os.path.dirname(copyright_html), "licenses")
    with open(os.path.join(licences_dir, "MIT.txt"), encoding="utf-8") as f:
        mit_body = split("MIT", f.read())[1]
    std.entries.append(("MIT", mit_heads, mit_body))
    if unicode_heads:
        with open(os.path.join(licences_dir, "Unicode-3.0.txt"), encoding="utf-8") as f:
            text = clean(f.read())
        std.entries.append(("Unicode-3.0", [], text))
        std.notes.append("its Unicode tables (library/core/src/unicode/unicode_data.rs) are under the Unicode License v3: "
                         + "; ".join(unicode_heads))
    std.notes.append(f"the standard library as Rust {version} lists it (share/doc/rust/COPYRIGHT-library.html); the crates it is built "
                     f"from are listed as components of their own, from «Rust {version}'s standard library»")
    out.append(std)
    outoftree = page.split('id="out-of-tree-dependencies"', 1)[1]
    for name_version, body in re.findall(r"<h3>📦 (\S+)</h3>(.*?)(?=<h3>📦 |$)", outoftree, re.S):
        name, ver = re.match(r"(.+?)-(\d[\w.+-]*)$", name_version).groups()
        linked = STD_CRATES.get(name)
        if linked is None:
            fail(f"Rust's standard library lists {name_version}: add it to STD_CRATES (linked into our targets or not)")
        if linked is not True:
            continue
        expression = html.unescape(re.search(r"<b>License:</b>\s*(.*?)</p>", body, re.S).group(1)).strip()
        files = {html.unescape(n): html.unescape(t) for n, t in
                 re.findall(r"<summary><code>(.*?)</code></summary>\s*<pre>(.*?)</pre>", body, re.S)}
        component = Component(name, ver, f"Rust {version}'s standard library", set(where))
        chosen = choose(name, expression, files)
        if chosen is None:
            fail(f"Rust's {name_version} ({expression}): no notice carries a licence of the expression")
        check_permissive(name, expression, [lid for lid, _ in chosen])
        add(component, chosen)
        out.append(component)
    return out


def gooby_component(tree, where):
    """Gooby's strategies, ported into the client core (rust-client/dpi_split.rs): wherever the core goes."""
    lic = lambda f: open(os.path.join(tree, "app/src/main/assets/licenses", f), encoding="utf-8").read()
    with open(os.path.join(tree, "rust-client/dpi_split.rs"), encoding="utf-8") as f:
        revision = re.search(r"Gooby, https://github\.com/Endlad2/Gooby \(revision ([0-9a-f]+)", f.read()).group(1)
    gooby = Component("Gooby", revision, "ported into rust-client/dpi_split.rs", {where})
    add(gooby, [("Apache-2.0", lic("Gooby-LICENSE.txt"))])
    gooby.notices = [clean(lic("Gooby-NOTICE.txt"))]
    return gooby


def tree_components(tree, musl_copyright):
    """The third-party code this tree keeps (NOTICE) and musl, which Zig links into the server."""
    out = [gooby_component(tree, "app")]
    lic = lambda f: open(os.path.join(tree, "app/src/main/assets/licenses", f), encoding="utf-8").read()
    lucide = Component("Lucide", "(icons)", "drawn in the app's and the panel's code", {"app", "server"})
    lucide_text = clean(lic("Lucide-LICENSE.txt"))
    lucide.entries.append(("combined", [carries(lucide_text)], lucide_text))
    out.append(lucide)
    qr = Component("qrcode-generator", "(minified)", "embedded in the server's web panel", {"server"})
    add(qr, [("MIT", lic("qrcode-generator-LICENSE"))])
    out.append(qr)
    with open(musl_copyright, encoding="utf-8") as f:
        musl_text = f.read()
    with open(os.path.join(tree, "ci/Dockerfile.server"), encoding="utf-8") as f:
        zig = re.search(r"(?m)^ARG ZIG=(\S+)$", f.read()).group(1)
    musl = Component("musl", f"(Zig-{zig})", "linked into the server by Zig", {"server"})
    musl.entries.append(("MIT", [], clean(musl_text)))
    musl.notes.append("its COPYRIGHT file, whole: MIT, with its authors and the parts under other terms")
    out.append(musl)
    # Zig links its own runtime pieces (compiler_rt, the libc start-up glue) as it links the server: listed so their notice is
    # there whatever of them a build takes in (the review's backlog: not proven either way)
    with open(os.path.join(os.path.dirname(musl_copyright), "..", "..", "..", "LICENSE"), encoding="utf-8") as f:
        zig_text = f.read()
    zig_rt = Component("Zig runtime", f"(Zig-{zig})", "linked into the server by Zig", {"server"})
    add(zig_rt, [("MIT", zig_text)])
    zig_rt.notes.append("what Zig itself links in (compiler_rt, its start-up code), under Zig's licence")
    out.append(zig_rt)
    return out


CSQTT_HEAD = [
    "CSQTT: third-party components",
    "",
    "The CSQTT app (its Android code and the client core) and the CSQTT server are built with the components below, "
    "{total} of them. Each is listed under the licence it is used under: its version, where it comes from and which of "
    "the two carries it (the app also carries the server, which it installs), then its copyright lines. Each licence's "
    "text follows its list, once; a component whose licence file words its licence differently carries its own text, "
    "and a NOTICE a component carries is given whole. Where a component offers a choice of licences, it is used under "
    "the first of {preference}… that its files carry.",
    "",
    "Generated by ci/third-party.py from rust-client/Cargo.lock, rust-server/Cargo.lock, the app's release dependencies "
    "and the notices of Rust and musl: do not edit it by hand, run ci/third-party.sh.",
]
CSQ_SOCKS_HEAD = [
    "csq-socks: third-party components",
    "",
    "csq-socks runs the CSQTT client core (rust-client, https://github.com/SanityProtocol/csqtt), built for x86_64 Linux and "
    "Windows, which is built with the components below, {total} of them. Each is listed under the licence it is used under: "
    "its version and where it comes from, then its copyright lines. Each licence's text follows its list, once; a component "
    "whose licence file words its licence differently carries its own text, and a NOTICE a component carries is given whole. "
    "Where a component offers a choice of licences, it is used under the first of {preference}… that its files carry.",
    "",
    "Generated by ci/third-party.py --program csq-socks from rust-client/Cargo.lock and Rust's notices.",
]


def render(components, header=CSQTT_HEAD, tags=("app", "server")):
    groups = defaultdict(list)  # licence → [(component, head, body)]
    for c in components:
        for lid, head, body in c.entries:
            groups[lid].append((c, head, body))
    main = {}
    for lid, members in groups.items():
        bodies = Counter(flat(body) for _, _, body in members if body is not None)
        # the text most of its components carry; of two as common, the shorter (ISC: rustls-webpki's adds its own sentence)
        best = min(bodies.items(), key=lambda kv: (-kv[1], len(kv[0]))) if bodies else None
        main[lid] = STATED.get(lid) if lid == "combined" or not bodies else next(b for _, _, b in members if b is not None and flat(b) == best[0])
    for lid, members in groups.items():  # a component with no file of its own reads the group's text
        if main[lid] is None and any(body is None for _, _, body in members):
            fail(f"{TITLES[lid]}: a component needs the group's text and no component carries it")
    where = lambda c: ", ".join(w for w in tags if w in c.where)
    order = sorted(groups, key=lambda lid: (lid == "combined", -len(groups[lid]), lid))
    noticed = set()  # a component in several groups gives its NOTICE once
    out = [line.format(total=len(components), preference=", ".join(PREFERENCE[:5])) for line in header]
    for lid in order:
        members = sorted(groups[lid], key=lambda m: m[0].key())
        out += ["", f"# {TITLES[lid]} · {len(members)}"]
        owns = []
        for c, head, body in members:
            out.append(f"- {c.name} {c.version} · {c.source} · {where(c)}")
            lines = list(head)
            if body is not None and main[lid] is not None and flat(body) != flat(main[lid]):
                lines.append("(its own wording, below)")
                owns.append((f"{c.name} {c.version}", "\n".join(head + [""] + [body]) if head else body))
            elif lid == "combined":
                lines.append("(its licence files, below)")
                owns.append((f"{c.name} {c.version}", body))
            out += ["    " + l for l in lines + [f"Note: {n}" for n in c.notes if (lid != "Unicode-3.0" or "Unicode" in n)]]
            if c.notices and c.key() not in noticed:
                noticed.add(c.key())
                for notice in c.notices:
                    owns.append((f"NOTICE of {c.name} {c.version}", notice))
                out.append("    (its NOTICE, below)")
        titles = [t for t, _ in owns]
        if len(titles) != len(set(titles)):
            fail(f"{TITLES[lid]}: two texts would carry one title {sorted(t for t in titles if titles.count(t) > 1)}: the readers could not tell them apart")
        if main[lid] is not None:
            out.append(f"= {TITLES[lid]}")
            out += ["    " + l if l else "" for l in main[lid].split("\n")]
        for title, text in owns:
            out.append(f"= {title}")
            out += ["    " + l if l else "" for l in text.split("\n")]
    return "\n".join(out) + "\n"


def main():
    args = sys.argv[1:]
    if args[:1] == ["--program"]:
        if len(args) != 6 or args[1] != "csq-socks" or args[2] != "--out":
            sys.exit(__doc__)
        out_file, tree, copyright_html = args[3:]
        components = rust_components(tree, CSQ_SOCKS) + std_components(tree, copyright_html, ("csq-socks",)) \
            + [gooby_component(tree, "csq-socks")]
        text = render(components, CSQ_SOCKS_HEAD, ("csq-socks",))
        with open(out_file, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        print(f"{out_file}: {len(components)} components, {len(text.encode())} bytes")
        return
    if len(args) != 4:
        sys.exit(__doc__)
    tree, android_json, copyright_html, musl_copyright = args
    components = rust_components(tree) + std_components(tree, copyright_html) + android_components(tree, android_json) \
        + tree_components(tree, musl_copyright)
    text = render(components)
    with open(os.path.join(tree, OUT), "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    counts = Counter(w for c in components for w in c.where)
    print(f"{OUT}: {len(components)} components (app {counts['app']}, server {counts['server']}), {len(text.encode())} bytes")


if __name__ == "__main__":
    main()
