"""Loaded through PYTHONPATH by the eval runner for the official harness, on every OS.

- swebench decodes the test output of a scenario as strict UTF-8 (docker_utils.exec_run_with_timeout); output with a
  byte that is not UTF-8 makes the scoring of that scenario crash, without a verdict. The output is decoded with the
  invalid bytes replaced instead: the verdict comes from the test results as usual.
- Windows: swebench writes its Linux shell scripts with Path.write_text, which turns LF into CRLF there and breaks them
  inside the container. Force LF.
"""

import pathlib
import sys
import threading
import time

if sys.platform == "win32":
    _write_text_orig = pathlib.Path.write_text

    def _write_text(self, data, encoding=None, errors=None, newline=None):
        return _write_text_orig(self, data, encoding=encoding, errors=errors, newline="\n" if newline is None else newline)

    pathlib.Path.write_text = _write_text


def exec_run_with_timeout(container, cmd, timeout=60):
    """swebench's exec_run_with_timeout, the output decoded with errors="replace"."""
    exec_result = b""
    exec_id = None
    exception = None
    timed_out = False

    def run_command():
        nonlocal exec_result, exec_id, exception
        try:
            exec_id = container.client.api.exec_create(container.id, cmd)["Id"]
            exec_stream = container.client.api.exec_start(exec_id, stream=True)
            for chunk in exec_stream:
                exec_result += chunk
        except Exception as e:
            exception = e

    thread = threading.Thread(target=run_command)
    start_time = time.time()
    thread.start()
    thread.join(timeout)
    if exception:
        raise exception
    if thread.is_alive():
        if exec_id is not None:
            exec_pid = container.client.api.exec_inspect(exec_id)["Pid"]
            container.exec_run(f"kill -TERM {exec_pid}", detach=True)
        timed_out = True
    end_time = time.time()
    return exec_result.decode("utf-8", errors="replace"), timed_out, end_time - start_time


try:
    from swebench.harness import docker_utils as _docker_utils
except ImportError:  # not the harness's environment
    _docker_utils = None
if _docker_utils is not None:
    _docker_utils.exec_run_with_timeout = exec_run_with_timeout
