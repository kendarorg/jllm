"""The shims the eval runner puts on PYTHONPATH for the official harness: harnessfix on every OS, winshim on Windows
(swebench imports POSIX-only modules)."""

import importlib.util
import inspect
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SHIM = ROOT / "winshim"
FIX = ROOT / "harnessfix"


def _load(folder, name):
    spec = importlib.util.spec_from_file_location(f"shim_{folder.name}_{name}", folder / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_resource_stub_answers_the_open_file_limit():
    resource = _load(SHIM, "resource")
    soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
    assert soft == hard and soft > 4096
    assert resource.setrlimit(resource.RLIMIT_NOFILE, (soft, hard)) is None


def test_sitecustomize_forces_lf_on_windows(tmp_path):
    original = pathlib.Path.write_text
    try:
        _load(FIX, "sitecustomize")
        f = tmp_path / "eval.sh"
        f.write_text("a\nb\n")
        if sys.platform == "win32":
            assert f.read_bytes() == b"a\nb\n"
    finally:
        pathlib.Path.write_text = original


class _Api:
    def __init__(self, chunks):
        self.chunks = chunks

    def exec_create(self, container_id, cmd):
        return {"Id": "x"}

    def exec_start(self, exec_id, stream):
        return iter(self.chunks)


class _Container:
    id = "c"

    def __init__(self, chunks):
        self.client = type("Client", (), {"api": _Api(chunks)})()


def test_test_output_with_a_byte_that_is_not_utf8_is_decoded():
    if sys.platform == "win32":
        sys.path.insert(0, str(SHIM))
    from swebench.harness import docker_utils

    original = docker_utils.exec_run_with_timeout
    try:
        fix = _load(FIX, "sitecustomize")
        assert docker_utils.exec_run_with_timeout is fix.exec_run_with_timeout
        # the same signature as the function it replaces
        assert inspect.signature(original).parameters.keys() == inspect.signature(fix.exec_run_with_timeout).parameters.keys()
        out, timed_out, _ = fix.exec_run_with_timeout(_Container([b"PASSED a\n", b"\x9e\n", b"FAILED b\n"]), "x", 5)
        assert out == "PASSED a\n\ufffd\nFAILED b\n" and not timed_out
    finally:
        docker_utils.exec_run_with_timeout = original


def test_the_harness_imports():
    if sys.platform == "win32":
        sys.path.insert(0, str(SHIM))
    import swebench.harness.run_evaluation  # noqa: F401
