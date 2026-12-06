#!/usr/bin/env python3
"""Regression tests for the two RC.2 client-suite false failures."""
import importlib.util
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, ROOT / path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


server = load("server_log_probe", "testbed/server_log_probe.py")
canvas = load("check_canvas_target", "scripts/check-canvas-target.py")


def identity(source):
    official = source == "official"
    return dict(source=source, revision=canvas.REVISION, channel="26.3",
                official_build=1045 if official else None,
                sha256="a" * 64,
                expected_runtime="26.3-1045-8f1bc5c" if official else "26.3-DEV-8f1bc5c")


def banner(version):
    return f"[02:42:26 INFO]: [bootstrap] Loading Canvas {version} (1970-01-01T00:00:00Z) for Minecraft 26.3\n"


class ValidationProbeTest(unittest.TestCase):
    def test_expected_deferrals_only(self):
        prefix = "[02:39:08 INFO]: [DHS] [DEBUG] LOD refresh deferred: "
        self.assertEqual([], server.server_errors([prefix + "CancellationException\n",
                                                  prefix + "RejectedExecutionException\n"]))
        for line in [prefix + "IllegalStateException", prefix + "CancellationException unexpected suffix",
                     "[02:39:08 ERROR]: [DHS] [DEBUG] LOD refresh deferred: CancellationException",
                     "[02:39:08 INFO]: [Other] [DEBUG] LOD refresh deferred: CancellationException",
                     "java.util.concurrent.CancellationException", "java.lang.AssertionError",
                     "[02:39:08 ERROR]: LOD refresh failed"]:
            with self.subTest(line=line):
                self.assertEqual([line], server.server_errors([line]))

    def test_log_offsets(self):
        self.assertEqual(["java.lang.IllegalStateException"], server.server_errors(
            ["old Exception", "normal message", "java.lang.IllegalStateException"], 2))
        with self.assertRaises(ValueError):
            server.server_errors([], 0)

    def test_reconstructed_banner(self):
        for version in ["26.3-DEV-HEAD@8f1bc5c", "26.3-DEV-8f1bc5c"]:
            self.assertEqual([version], canvas.validate_runtime(identity("reconstructed"), banner(version)))

    def test_official_banner(self):
        for version in ["26.3-1045-8f1bc5c", "26.3-1045-HEAD@8f1bc5c"]:
            self.assertEqual([version], canvas.validate_runtime(identity("official"), banner(version)))

    def test_wrong_or_missing_runtime_rejected(self):
        for version in ["26.3-DEV-HEAD@deadbee", "26.3-DEV-HEAD@8f1bc5cX", "26.3-1045-8f1bc5c"]:
            with self.subTest(version=version), self.assertRaises(ValueError):
                canvas.validate_runtime(identity("reconstructed"), banner(version))
        for version in ["26.3-DEV-HEAD@8f1bc5c", "26.3-1044-HEAD@8f1bc5c", "26.3-1045-HEAD@deadbee"]:
            with self.subTest(version=version), self.assertRaises(ValueError):
                canvas.validate_runtime(identity("official"), banner(version))
        with self.assertRaises(ValueError):
            canvas.validate_runtime(identity("reconstructed"), "expected 26.3-DEV-8f1bc5c")
        with self.assertRaises(ValueError):
            canvas.validate_runtime(identity("reconstructed"),
                                    banner("26.3-DEV-HEAD@8f1bc5c") + banner("26.3-DEV-HEAD@deadbee"))

    def test_invalid_identity_rejected(self):
        record = identity("official")
        record["official_build"] = 1044
        with self.assertRaises(ValueError):
            canvas.validate_runtime(record, banner("26.3-1045-8f1bc5c"))


if __name__ == "__main__":
    unittest.main()
