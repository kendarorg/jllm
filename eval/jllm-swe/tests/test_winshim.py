"""The Windows shim the eval runner puts on PYTHONPATH for the official harness (swebench imports POSIX-only modules)."""

import importlib.util
import pathlib
import sys

SHIM = pathlib.Path(__file__).resolve().parent.parent / "winshim"


def _load(name):
    spec = importlib.util.spec_from_file_location(f"shim_{name}", SHIM / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_resource_stub_answers_the_open_file_limit():
    resource = _load("resource")
    soft, hard = resource.getrlimit(resource.RLIMIT_NOFILE)
    assert soft == hard and soft > 4096
    assert resource.setrlimit(resource.RLIMIT_NOFILE, (soft, hard)) is None


def test_sitecustomize_forces_lf(tmp_path):
    original = pathlib.Path.write_text
    try:
        _load("sitecustomize")
        f = tmp_path / "eval.sh"
        f.write_text("a\nb\n")
        assert f.read_bytes() == b"a\nb\n"
    finally:
        pathlib.Path.write_text = original


def test_the_harness_imports():
    if sys.platform == "win32":
        sys.path.insert(0, str(SHIM))
    import swebench.harness.run_evaluation  # noqa: F401
