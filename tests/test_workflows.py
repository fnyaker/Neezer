# This file is part of Neezer.
#
# Distributed under terms of the GNU AGPLv3 license.

"""The CI workflows keep CLAUDE.md's promise: an artifact is published only
after it was tested in its shipped form, and a cache cannot ship a stale one."""

import importlib.util
import os
import re
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WORKFLOWS = os.path.join(ROOT, ".github", "workflows")

yaml = None
if importlib.util.find_spec("yaml"):
    import yaml


def load(name):
    with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as f:
        return yaml.safe_load(f)


def release_steps(job):
    return [
        step
        for step in job.get("steps", [])
        if "softprops/action-gh-release" in str(step.get("uses", ""))
    ]


@unittest.skipUnless(yaml, "PyYAML absent")
class PublishAfterTestsTestCase(unittest.TestCase):
    def test_mobile_releases_only_from_publish_after_every_test(self):
        jobs = load("mobile.yaml")["jobs"]
        writers = [name for name, job in jobs.items() if release_steps(job)]
        self.assertEqual(writers, ["publish"])
        needs = set(jobs["publish"]["needs"])
        self.assertTrue({"apk", "jvm", "lint", "emulator", "instrumented"} <= needs)
        self.assertEqual(jobs["apk"]["permissions"], {"contents": "read"})

    def test_android_releases_only_after_the_emulator(self):
        jobs = load("android.yaml")["jobs"]
        writers = [name for name, job in jobs.items() if release_steps(job)]
        self.assertEqual(writers, ["publish"])
        self.assertTrue({"apk", "emulator"} <= set(jobs["publish"]["needs"]))

    def test_release_packages_are_attached_together_and_builds_cannot_write(self):
        data = load("release.yaml")
        self.assertEqual(data["permissions"], {"contents": "read"})
        jobs = data["jobs"]
        writers = sorted(name for name, job in jobs.items() if release_steps(job))
        self.assertEqual(writers, ["files", "publish"])
        self.assertEqual(
            set(jobs["publish"]["needs"]), {"arch", "deb", "rpm", "appimage", "flatpak"}
        )

    def test_docker_public_tags_come_after_both_smokes(self):
        steps = load("docker.yaml")["jobs"]["build"]["steps"]
        names = [step.get("name", "") for step in steps]

        def index(fragment):
            return next(i for i, n in enumerate(names) if fragment in n)

        publish = index("Publish the tags")
        self.assertGreater(publish, index("(amd64)"))
        self.assertGreater(publish, index("(arm64"))
        # The only build-push that pushes uses the staging tag, never the
        # public ones.
        for step in steps:
            if "build-push-action" in str(step.get("uses", "")) and step["with"].get("push"):
                self.assertIn("stage", step["with"]["tags"])


@unittest.skipUnless(yaml, "PyYAML absent")
class NativeCacheKeyTestCase(unittest.TestCase):
    def test_key_covers_every_crate_the_library_compiles(self):
        jobs = load("mobile.yaml")["jobs"]
        step = next(
            s for s in jobs["native"]["steps"] if s.get("id") == "native"
        )
        key = step["with"]["key"]
        for path in (
            "android/nscore/**",
            "webapp/measure/**",
            "webapp/trainer/**",
            "webapp/appcore/**",
            "webapp/rhythm/**",
            "desktop/crates/**",
            "mobile/rust/crates/**",
        ):
            self.assertIn(f"'{path}'", key)
        self.assertIn("env.NDK_VERSION", key)
        self.assertIn("cargo-ndk-", key)

    def test_every_local_path_dependency_is_hashed(self):
        """A new `path =` dependency must be added to the key, or a stale
        libnz_ffi.so ships."""
        jobs = load("mobile.yaml")["jobs"]
        key = next(s for s in jobs["native"]["steps"] if s.get("id") == "native")["with"]["key"]
        hashed = re.findall(r"'([^']+)'", key)
        roots = [h[:-3] for h in hashed if h.endswith("/**")]
        seen = set()
        for base in ("mobile/rust", "desktop/crates"):
            for dirpath, _dirs, files in os.walk(os.path.join(ROOT, base)):
                if "target" in dirpath.split(os.sep) or "Cargo.toml" not in files:
                    continue
                with open(os.path.join(dirpath, "Cargo.toml"), encoding="utf-8") as f:
                    text = f.read()
                for rel in re.findall(r'path\s*=\s*"([^"]+)"', text):
                    target = os.path.normpath(os.path.join(dirpath, rel))
                    seen.add(os.path.relpath(target, ROOT))
        missing = [
            p
            for p in sorted(seen)
            if not any(p == r or p.startswith(r + "/") for r in roots)
            and not any(p == h for h in hashed)
        ]
        self.assertEqual(missing, [], "path dependencies absent from the native cache key")


if __name__ == "__main__":
    unittest.main()
