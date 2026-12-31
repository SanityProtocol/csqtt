#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 SanityProtocol
# SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
"""The sources and the notices of Docker mode's root filesystem (card p3-third-party; the operator, 2026-12-16: «Publish sources
beside it»). The images are Alpine Linux's packages (ci/build-rootfs.sh); several are under the GPL, the LGPL or the MPL, whose
binaries we hand out only with their source.

  ci/rootfs-sources.py <rootfs dir>

<rootfs dir> holds csqtt-rootfs-<arch>.tar.gz (one or more). Written beside them, both uploaded beside the images at a release:
- csqtt-rootfs-sources.tar.gz: for every source package with no permissive choice in its licence, Alpine's recipe at the aports
  commit the package was built from (APKBUILD, patches, its own files) and every upstream archive the recipe names, each
  checked against the recipe's sha512 — the complete source of the binaries the images carry.
- csqtt-rootfs-THIRD-PARTY.txt: every package of the images with its version, licence, source package and aports commit, and
  the licence texts those sources carry.
Reproducible: members sorted, owners 0:0, every mtime the minirootfs release's (ci/build-rootfs.sh RELEASED), gzip with no name
and no time. A recipe is evaluated with sh inside the amd64 image itself (docker import, no network), never on the host.
The recipes come from Alpine's GitLab, or from its mirror on GitHub when GitLab fails (class Recipes): the same files either way.
"""
import gzip
import hashlib
import http.client
import importlib.util
import io
import os
import re
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from collections import defaultdict

CI = os.path.dirname(os.path.abspath(__file__))
sys.dont_write_bytecode = True  # the licence parser is ci/third-party.py's; no __pycache__ left in ci/
spec = importlib.util.spec_from_file_location("third_party", os.path.join(CI, "third-party.py"))
third_party = importlib.util.module_from_spec(spec)
spec.loader.exec_module(third_party)

APORTS = "https://gitlab.alpinelinux.org/alpine/aports/-/archive/{commit}/aports.tar.gz?path=main/{origin}"
# Alpine's own mirror of aports, read when GitLab fails: since 2026-12-18 gitlab.alpinelinux.org answers GitHub's runners
# «418 I'm a teapot» (2.6.1 item 15)
MIRROR = "https://github.com/alpinelinux/aports"
DISTFILES = "https://distfiles.alpinelinux.org/distfiles/{branch}/{name}"
COPYLEFT = re.compile(r"^(A?GPL|LGPL|MPL)-")
LICENCE_FILE = re.compile(r"(?i)^(COPYING|COPYRIGHT|LICEN[CS]E|NOTICE)([._-].*)?$")
TEXTS = (  # the copyleft licences the notices carry, told by their words
    ("GPL-2.0", r"GNU GENERAL PUBLIC LICENSE\s+Version 2, June 1991"),
    ("GPL-3.0", r"GNU GENERAL PUBLIC LICENSE\s+Version 3, 29 June 2007"),
    ("LGPL-2.1", r"GNU LESSER GENERAL PUBLIC LICENSE\s+Version 2\.1, February 1999"),
    ("LGPL-3.0", r"GNU LESSER GENERAL PUBLIC LICENSE\s+Version 3, 29 June 2007"),
    ("MPL-2.0", r"Mozilla Public License,? Version 2\.0"),
)
# a licence no source carries the text of: its own text, kept in ci/third-party/ (ca-certificates' recipe names the MPL 2.0 and
# its archive, Alpine's, holds no copy)
OWN_TEXTS = {"MPL-2.0": ("third-party/MPL-2.0", "the MPL 2.0's own text, https://www.mozilla.org/MPL/2.0/")}
USER_AGENT = "csqtt-ci rootfs-sources"
# a licence file that names a holder; one that names none (libcap's) leaves the holders to the source files' headers, so that
# package's source ships with its notices (the verify's finding 1)
# the permissive licences that ask for the holders' notice in binary copies (Apache-2.0 and zlib's do not: OpenSSL's LICENSE.txt
# names no holder and needs none)
NOTICE_IN_BINARY = {"BSD-2-Clause", "BSD-3-Clause", "MIT", "ISC"}
HOLDER = re.compile(r"(?im)^\s*(copyright\s*(\(c\)|©|\d)|\(c\)\s*\d|©).*$")


def names_holder(text):
    """A copyright line of the package's own: not the FSF's on a GPL text it embeds nor that text's «Copyright (C) <year>
    <name of author>» template (libcap's License carries the GPL-2.0)."""
    return any(not re.search(r"Free Software Foundation|<year>|\[yyyy\]|\{yyyy\}", m.group(0)) for m in HOLDER.finditer(text))


def fail(message):
    sys.exit(f"rootfs-sources.py: {message}")


def fetch(url):
    if not url.startswith(("https://", "http://")):
        raise ValueError(f"not a web address: {url}")
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    for attempt in (1, 2):  # once more after 30 s when the server did not answer or answered 429 / 5xx (card ci-cache)
        try:
            with urllib.request.urlopen(request, timeout=300) as response:
                return response.read()
        except (OSError, http.client.HTTPException) as e:  # URLError, a timeout, a reset or a cut read
            if attempt == 2 or (isinstance(e, urllib.error.HTTPError) and e.code != 429 and e.code < 500):
                raise
            print(f"rootfs-sources.py: {url}: {e}; once more in 30 s", file=sys.stderr)
            time.sleep(30)


class Recipes:
    """Alpine's recipe of a source package: the regular files under main/<origin>/ at the aports commit the package was built
    from, {path below main/<origin>/: bytes}. GitLab's archive first; from the first time it fails (a refusal, no answer, not an
    archive), the same commits from MIRROR for the rest of the run. The files are the same: GitLab's archive is `git archive`,
    which would differ from the blobs only through .gitattributes, and aports' sets no export-ignore, export-subst or eol
    (compared byte for byte for every source package of the 2.6.0 images, 2026-12-19)."""

    def __init__(self, wanted):
        self.wanted = sorted(wanted)  # every (origin, commit) of the run
        self.mirror = None  # {(origin, commit): files}, once GitLab has failed
        self.answered = {}  # where from → how many recipes, for the run's last line

    def files(self, origin, commit):
        if self.mirror is None:
            url = APORTS.format(commit=commit, origin=origin)
            try:
                with tarfile.open(fileobj=io.BytesIO(fetch(url)), mode="r:gz") as archive:
                    files = {}
                    for m in archive.getmembers():
                        rel = m.name.split(f"/main/{origin}/", 1)
                        if m.isreg() and len(rel) == 2:
                            files[rel[1]] = archive.extractfile(m).read()
                return self.took(APORTS.split("/")[2], files)
            except (OSError, http.client.HTTPException, tarfile.TarError) as e:
                print(f"rootfs-sources.py: {url}: {e}; the recipes come from {MIRROR}, at the same commits, from here on",
                      file=sys.stderr)
                self.mirror = mirror_recipes(self.wanted)
        return self.took(MIRROR.split("://", 1)[1], self.mirror[(origin, commit)])

    def took(self, where, files):
        self.answered[where] = self.answered.get(where, 0) + 1
        return files


def mirror_recipes(wanted):
    """{(origin, commit): files} for every pair of `wanted`, from MIRROR with no history and no other package's files: the commits
    and their trees in one shallow fetch (4.3 MB for the 2.6.0 images), then only the blobs under each main/<origin>/ in a
    second (155 KB). git checks every object it receives against its name: these are the very commits' files."""
    with tempfile.TemporaryDirectory(prefix="csqtt-aports-") as where:
        def git(*args, data=None, network=False):
            for attempt in (1, 2):  # a fetch once more after 30 s, as fetch()
                run = subprocess.run(["git", "-C", where, *args], input=data, capture_output=True,
                                     env={**os.environ, "GIT_TERMINAL_PROMPT": "0"})
                if run.returncode == 0:
                    return run.stdout
                if not network or attempt == 2:
                    fail(f"{MIRROR}: git {args[0]}: {run.stderr.decode(errors='replace').strip()}")
                print(f"rootfs-sources.py: {MIRROR}: git {args[0]} failed; once more in 30 s", file=sys.stderr)
                time.sleep(30)

        git("init", "--quiet", "--bare")
        git("remote", "add", "origin", MIRROR)
        git("config", "remote.origin.promisor", "true")
        git("config", "remote.origin.partialclonefilter", "blob:none")
        git("fetch", "--quiet", "--no-tags", "--depth", "1", "--filter=blob:none", "origin", *sorted({c for _, c in wanted}),
            network=True)
        blobs = {}  # (origin, commit) → {path: blob id}
        for origin, commit in wanted:
            top = f"main/{origin}/"
            blobs[(origin, commit)] = files = {}
            for line in git("ls-tree", "-r", "-z", commit, "--", top).split(b"\0"):
                if line:
                    meta, path = line.split(b"\t", 1)
                    mode, kind, oid = meta.decode().split()
                    if kind == "blob" and mode != "120000":  # as the archive's regular files: no symlink, no submodule
                        files[path.decode()[len(top):]] = oid
        oids = sorted({oid for files in blobs.values() for oid in files.values()})
        git("-c", "fetch.negotiationAlgorithm=noop", "fetch", "--quiet", "--no-tags", "--no-write-fetch-head",
            "--recurse-submodules=no", "--filter=blob:none", "--stdin", "origin", data="".join(o + "\n" for o in oids).encode(),
            network=True)
        return {key: {path: git("cat-file", "blob", oid) for path, oid in files.items()} for key, files in blobs.items()}


def installed(image):
    """apk's database of one image: a dict per package (P name, V version, o origin, L licence, c commit, A arch)."""
    with tarfile.open(image, "r:gz") as tar:
        data = tar.extractfile("./lib/apk/db/installed").read().decode()
    out = []
    for record in data.split("\n\n"):
        fields = dict(line.split(":", 1) for line in record.split("\n") if len(line) > 2 and line[1] == ":")
        if "P" in fields:
            out.append(fields)
    return out


def copyleft(expression):
    """No alternative of the expression is free of the GPL, the LGPL and the MPL: its source must go with its binaries. A
    licence neither copyleft nor on ci/third-party.py's permissive list stops the run (the review's F11: decide first)."""
    for alt in third_party.alternatives(expression):
        for lid in alt:
            if not COPYLEFT.match(lid) and lid not in third_party.PERMISSIVE:
                fail(f"{expression}: {lid} is neither copyleft nor on the permissive list: decide about it first")
    return all(any(COPYLEFT.match(lid) for lid in alt) for alt in third_party.alternatives(expression))


def recipe_values(image, recipe, carch):
    """The recipe's `source` and `sha512sums`, as sh reads the APKBUILD inside the image, with no network."""
    script = ('mkdir /r && cd /r && tar -xf - && . ./APKBUILD >/dev/null 2>&1; printf "%s\\n" "$source"; echo @@@; '
              'printf "%s\\n" "$sha512sums"')
    run = subprocess.run(["docker", "run", "--rm", "-i", "--network", "none", "-e", f"CARCH={carch}", image, "sh", "-c", script],
                         input=recipe, capture_output=True, check=True)
    source, sums = run.stdout.decode().split("@@@\n", 1)
    entries = source.split()
    checks = dict(reversed(line.split(None, 1)) for line in sums.strip().split("\n") if line.strip())
    return entries, {name.strip(): digest for name, digest in checks.items()}


def main(rootfs_dir):
    with open(os.path.join(CI, "build-rootfs.sh"), encoding="utf-8") as f:
        script = f.read()
    alpine = re.search(r"(?m)^ALPINE=(\S+)$", script).group(1)
    branch = re.search(r"(?m)^BRANCH=(\S+)$", script).group(1)
    released = re.search(r"(?m)^RELEASED=(\S+)$", script).group(1)
    import datetime
    mtime = int(datetime.datetime.strptime(released, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=datetime.timezone.utc).timestamp())
    images = sorted(f for f in os.listdir(rootfs_dir) if re.fullmatch(r"csqtt-rootfs-(amd64|arm64|armv7)\.tar\.gz", f))
    if not images:
        fail(f"no csqtt-rootfs-<arch>.tar.gz in {rootfs_dir}")
    packages = {}  # (name, version) → fields, with the arches it is in
    for image in images:
        for p in installed(os.path.join(rootfs_dir, image)):
            packages.setdefault((p["P"], p["V"]), {**p, "arches": set()})["arches"].add(p["A"])
    origins = defaultdict(lambda: {"licences": set(), "arches": set(), "names": set()})  # (origin, commit, version)
    for (name, version), p in packages.items():
        o = origins[(p["o"], p["c"], version)]
        o["licences"].add(p["L"])
        o["arches"] |= p["arches"]
        o["names"].add(name)
    sourced = {key for key, o in origins.items() if any(copyleft(l) for l in o["licences"])}

    base = next(i for i in images if "amd64" in i) if any("amd64" in i for i in images) else images[0]
    tag = f"csqtt-rootfs-sources:{os.getpid()}"
    subprocess.run(["docker", "import", os.path.join(rootfs_dir, base), tag], check=True, capture_output=True)
    members = {}  # path in the archive → bytes
    texts = {}  # licence text → (licence, [where it is])
    own_texts = defaultdict(list)  # a permissive package's source: [(file, text)], its notices whole (the review's F4)
    no_holder = set()  # permissive packages whose licence files name no holder: their sources ship
    recipes = Recipes({(origin, commit) for origin, commit, _ in origins})
    try:
        # every source package: a copyleft one's sources ship; a permissive one's are read for their licence files alone
        for origin, commit, version in sorted(origins):
            ship = (origin, commit, version) in sourced
            top = f"{origin}-{version}"
            recipe_files = recipes.files(origin, commit)
            if "APKBUILD" not in recipe_files:
                fail(f"{origin} at {commit}: no APKBUILD")
            recipe = io.BytesIO()
            with tarfile.open(fileobj=recipe, mode="w:") as t:
                for name, data in sorted(recipe_files.items()):
                    info = tarfile.TarInfo(name)
                    info.size = len(data)
                    t.addfile(info, io.BytesIO(data))
            upstream = {}  # the upstream archives, by name
            entries, sums = set(), {}
            for arch in sorted(origins[(origin, commit, version)]["arches"]):
                got, checks = recipe_values(tag, recipe.getvalue(), arch)
                entries.update(got)
                sums.update(checks)
            fetched = set()
            for entry in sorted(entries):
                if "://" not in entry:
                    fetched.add(entry)
                    if entry not in recipe_files:
                        fail(f"{origin}: the recipe names {entry}, which its directory does not hold")
                    continue
                name, url = entry.split("::", 1) if "::" in entry else (entry.rsplit("/", 1)[-1], entry)
                if name not in sums:
                    fail(f"{origin}: no sha512 for {name}")
                data = None
                for where in (DISTFILES.format(branch=branch, name=name), url):
                    try:
                        data = fetch(where)
                    except Exception:
                        continue
                    if hashlib.sha512(data).hexdigest() == sums[name]:
                        break
                    data = None
                if data is None:
                    fail(f"{origin}: {name} is neither on Alpine's distfiles nor at {url} with the recipe's sha512")
                fetched.add(name)
                upstream[name] = data
            if set(sums) - fetched:
                fail(f"{origin}: the recipe checks {sorted(set(sums) - fetched)}, which its source list does not name")
            found = [(name, text_name, text) for name, data in sorted(upstream.items()) for text_name, text in licence_texts(name, data)]
            taken = {lid for l in origins[(origin, commit, version)]["licences"]
                     for alt in third_party.alternatives(l) if not any(COPYLEFT.match(x) for x in alt) for lid in alt}
            if not ship and found and taken & NOTICE_IN_BINARY and not any(names_holder(text) for _, _, text in found):
                ship = True
                no_holder.add((origin, commit, version))
            if ship:
                for name, data in list(recipe_files.items()) + list(upstream.items()):
                    members[f"{top}/{name}"] = data
            for name, text_name, text in found:
                if (origin, commit, version) not in sourced:
                    own_texts[top].append((text_name, text))
                    continue
                for lid, rx in TEXTS:
                    if re.search(rx, text):
                        texts.setdefault(text, (lid, []))[1].append(f"{top}/{name}: {text_name}")
                        break
                else:
                    own_texts[top].append((text_name, text))  # a shipped source's other licence (musl's MIT COPYRIGHT)
    finally:
        subprocess.run(["docker", "image", "rm", tag], capture_output=True)

    needed = {lid for key in sourced for l in origins[key]["licences"] for alt in third_party.alternatives(l) for lid in alt
              if COPYLEFT.match(lid)}
    carried = {lid for lid, _ in texts.values()}
    for lid, (path, said) in OWN_TEXTS.items():
        if any(l.startswith(lid) for l in needed) and lid not in carried:
            with open(os.path.join(CI, path), encoding="utf-8") as f:
                texts[f.read()] = (lid, [said])
            carried.add(lid)
    missing = sorted(l for l in needed if not any(l.startswith(c) for c in carried))
    if missing:
        fail(f"no source carries the text of {missing}: add one")

    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode="w:", format=tarfile.GNU_FORMAT) as tar:
        for path in sorted(members):
            info = tarfile.TarInfo(path)
            info.size, info.mtime, info.mode = len(members[path]), mtime, 0o644
            tar.addfile(info, io.BytesIO(members[path]))
    sources = os.path.join(rootfs_dir, "csqtt-rootfs-sources.tar.gz")
    with open(sources, "wb") as f:
        with gzip.GzipFile(filename="", mode="wb", fileobj=f, mtime=0, compresslevel=9) as gz:
            gz.write(raw.getvalue())

    lines = [
        "CSQTT: Docker mode's root filesystem, its packages and their licences",
        "",
        f"csqtt-rootfs-<arch>.tar.gz is Alpine Linux {alpine}'s minirootfs with iptables and iproute2 installed (ci/build-rootfs.sh "
        "in https://github.com/SanityProtocol/csqtt). Its packages keep their own licences, listed below. Each package whose "
        "licence is the GNU GPL, the GNU LGPL or the MPL has its complete source in csqtt-rootfs-sources.tar.gz, beside this "
        "file in the same release, and so has each package whose licence files name no copyright holder (its source files' "
        "headers do): Alpine's recipe (APKBUILD, patches and its own files, at the aports commit the package was "
        "built from) and the upstream archives the recipe names, checked against its sha512 sums. After the list: the licence "
        "files of each other package's own source, whole, then each copyleft licence's text once, as the sources carry it.",
        "",
        "Generated by ci/rootfs-sources.py from the images' own package database.",
        "",
        "# Packages: name version · licence · source package · aports commit · its source in csqtt-rootfs-sources.tar.gz",
    ]
    for (name, version), p in sorted(packages.items()):
        key = (p["o"], p["c"], version)
        top = f"{p['o']}-{version}"
        said = ("yes" if key in sourced else
                "yes: permissive, its licence files below; they name no holder, its source's headers do" if key in no_holder else
                "no: permissive, its licence files below" if top in own_texts
                else "no: permissive; its recipe names the licence, and its source carries no licence file")
        lines.append(f"- {name} {version} · {p['L']} · {p['o']} · {p['c'][:12]} · {said}")
    # each licence's text once (the sources' copies differ in the FSF's address and their layout; each stays whole in the
    # sources archive), with every source that carries a copy of it
    by_licence = defaultdict(list)
    for text, (lid, where) in sorted(texts.items(), key=lambda kv: (kv[1][0], kv[1][1][0])):
        by_licence[lid].append((text, where))
    for top in sorted(own_texts):
        for text_name, text in sorted(own_texts[top]):
            lines += ["", f"= {top}: {text_name}"]
            lines += ["    " + l.rstrip() if l.strip() else "" for l in text.replace("\r\n", "\n").strip("\n").split("\n")]
    for lid, copies in sorted(by_licence.items()):
        lines += ["", f"= {lid}: " + "; ".join(sorted(w for _, where in copies for w in where))]
        lines += ["    " + l.rstrip() if l.strip() else "" for l in copies[0][0].replace("\r\n", "\n").strip("\n").split("\n")]
    with open(os.path.join(rootfs_dir, "csqtt-rootfs-THIRD-PARTY.txt"), "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines).rstrip("\n") + "\n")
    size = os.path.getsize(sources)
    print(f"{sources}: {len(sourced) + len(no_holder)} source packages ({len(no_holder)} for their notices), {len(members)} files, {size} bytes, "
          f"sha256 {hashlib.sha256(open(sources, 'rb').read()).hexdigest()}; the recipes: "
          + ", ".join(f"{n} from {where}" for where, n in recipes.answered.items()))


def licence_texts(name, data):
    """The top-level COPYING / LICENSE files of an upstream tar archive: [(path, text)]."""
    if not re.search(r"\.tar(\.\w+)?$|\.tgz$", name):
        return []
    try:
        archive = tarfile.open(fileobj=io.BytesIO(data), mode="r:*")
    except tarfile.TarError:
        return []
    out = []
    for m in archive.getmembers():
        parts = m.name.strip("./").split("/")
        if m.isreg() and len(parts) <= 2 and LICENCE_FILE.match(parts[-1]):
            out.append((m.name, archive.extractfile(m).read().decode("utf-8", "replace")))
    return out


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    main(sys.argv[1])
