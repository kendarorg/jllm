"""Stub of the POSIX-only ``resource`` module so ``swebench`` imports on Windows (it only raises the open-file limit)."""

RLIMIT_NOFILE = 7


def getrlimit(_which):
    return (2**31 - 1, 2**31 - 1)


def setrlimit(_which, _limits):
    return None
