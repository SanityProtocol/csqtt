#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 SanityProtocol
# SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
"""ci/rootfs-sources.py's recipes, GitLab's or the mirror's (2.6.1 item 15), with no network: a local git repository stands for
GitHub's mirror and a local web server for GitLab, which serves that repository's `git archive` as GitLab does, or refuses.

  python3 ci/rootfs-sources-test.py
"""
import http.server
import importlib.util
import io
import os
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest import mock

sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("rootfs_sources", os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                                                             "rootfs-sources.py"))
rs = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rs)
for k in [k for k in os.environ if k.lower().endswith("_proxy")]:  # both servers are this machine's
    del os.environ[k]


def git(repo, *args):
    return subprocess.run(["git", "-C", repo, "-c", "user.name=t", "-c", "user.email=t@t", *args], capture_output=True,
                          check=True).stdout


class Gitlab(http.server.BaseHTTPRequestHandler):
    answer = "archive"  # archive, an HTTP code, or "page" (a 200 that is no archive)
    asked = []

    def do_GET(self):  # /<commit>/aports.tar.gz?path=main/<origin>
        Gitlab.asked.append(self.path)
        code, body = 200, b"<html>checking your browser</html>"
        if self.answer == "archive":
            commit, path = self.path.split("/")[1], self.path.split("?path=")[1]
            body = git(Test.repo, "archive", "--format=tar.gz", f"--prefix=aports-{commit}-{path.replace('/', '-')}/", commit,
                       path)
        elif self.answer not in ("page", "no answer"):
            code, body = int(self.answer), b""
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class Test(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.repo = repo = os.path.join(cls.tmp.name, "aports")
        git(cls.tmp.name, "init", "--quiet", repo)
        files = {".gitattributes": b"*.initd gitlab-language=shell\n", "main/foo/APKBUILD": b"pkgname=foo\n",
                 "main/foo/fix.patch": b"--- a\n+++ b\n", "main/foo/foo.initd": b"#!/sbin/openrc-run\n",
                 "main/foo/files/foo.conf": b"x=1\r\n", "main/foobar/APKBUILD": b"pkgname=foobar\n",
                 "main/bar/APKBUILD": b"pkgname=bar\n"}
        for path, data in files.items():
            os.makedirs(os.path.dirname(os.path.join(repo, path)), exist_ok=True)
            with open(os.path.join(repo, path), "wb") as f:
                f.write(data)
        os.chmod(os.path.join(repo, "main/foo/foo.initd"), 0o755)
        os.symlink("APKBUILD", os.path.join(repo, "main/foo/latest"))  # not a regular file: left out, as the archive's
        git(repo, "add", "-A")
        git(repo, "commit", "--quiet", "-m", "1")
        with open(os.path.join(repo, "main/bar/APKBUILD"), "wb") as f:
            f.write(b"pkgname=bar\npkgrel=1\n")
        git(repo, "commit", "--quiet", "-am", "2")
        c1, c2 = git(repo, "rev-parse", "HEAD~1", "HEAD").decode().split()
        git(repo, "config", "uploadpack.allowFilter", "true")  # as GitHub
        git(repo, "config", "uploadpack.allowAnySHA1InWant", "true")
        cls.want = {("foo", c1): {k[len("main/foo/"):]: v for k, v in files.items() if k.startswith("main/foo/")},
                    ("bar", c1): {"APKBUILD": b"pkgname=bar\n"}, ("bar", c2): {"APKBUILD": b"pkgname=bar\npkgrel=1\n"}}
        cls.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Gitlab)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.tmp.cleanup()

    def run_recipes(self, answer, port=None):
        """Both recipes through rs.Recipes: (what each gave, where from, GitLab's requests, what it said)"""
        Gitlab.answer, Gitlab.asked = answer, []
        url = f"http://127.0.0.1:{port or self.server.server_address[1]}/{{commit}}/aports.tar.gz?path=main/{{origin}}"
        with mock.patch.object(rs, "APORTS", url), mock.patch.object(rs, "MIRROR", "file://" + self.repo), \
                mock.patch.object(rs.time, "sleep"), mock.patch("sys.stderr", new_callable=io.StringIO) as said:
            recipes = rs.Recipes(self.want)
            got = {key: recipes.files(*key) for key in sorted(self.want)}
        return got, recipes.answered, len(Gitlab.asked), said.getvalue()

    def test_gitlab_answers(self):
        got, answered, asked, said = self.run_recipes("archive")
        self.assertEqual(got, self.want)
        self.assertEqual(answered, {f"127.0.0.1:{self.server.server_address[1]}": 3})
        self.assertEqual((asked, said), (3, ""))

    def test_gitlab_fails_the_mirror_gives_the_same_files(self):
        for answer, asked in (("418", 1), ("403", 1), ("429", 2), ("502", 2), ("page", 1), ("no answer", 0)):
            with self.subTest(answer=answer):
                got, answered, n, said = self.run_recipes(answer, port=closed_port() if answer == "no answer" else None)
                self.assertEqual(got, self.want)
                self.assertEqual(answered, {self.repo: 3})  # GitLab is asked for the first recipe only
                self.assertEqual(n, asked)
                self.assertIn(f"the recipes come from file://{self.repo}, at the same commits, from here on", said)

    def test_a_commit_the_mirror_lacks_stops_the_run(self):
        with mock.patch.object(rs, "MIRROR", "file://" + self.repo), mock.patch.object(rs.time, "sleep"), \
                mock.patch("sys.stderr", new_callable=io.StringIO), self.assertRaises(SystemExit) as stop:
            rs.mirror_recipes([("foo", "0" * 40)])
        self.assertIn(f"file://{self.repo}: git fetch: ", str(stop.exception))


def closed_port():
    """A port nothing listens on: GitLab gives no answer at all."""
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


if __name__ == "__main__":
    unittest.main()
