"""Windows only, loaded through PYTHONPATH: swebench writes its Linux shell scripts with Path.write_text, which
turns LF into CRLF here and breaks them inside the container. Force LF."""

import pathlib

_orig = pathlib.Path.write_text


def _write_text(self, data, encoding=None, errors=None, newline=None):
    return _orig(self, data, encoding=encoding, errors=errors, newline="\n" if newline is None else newline)


pathlib.Path.write_text = _write_text
