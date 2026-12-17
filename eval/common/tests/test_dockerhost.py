import socket

import pytest

from jllm_eval_common import dockerhost


def test_candidates_order():
    got = dockerhost.candidates({"DOCKER_HOST": " tcp://h:2375 "}, unix=True)
    assert got[:3] == ["tcp://h:2375", dockerhost.LOCALHOST_TCP, dockerhost.UNIX_SOCKET]
    assert len(got) == 3 + len(dockerhost.USER_SOCKETS) and all(c.startswith("unix://") for c in got[2:])
    win = dockerhost.candidates({}, unix=False, windows=True)
    assert win == [*dockerhost.NPIPES, dockerhost.LOCALHOST_TCP]
    assert dockerhost.candidates({}, unix=False) == [dockerhost.LOCALHOST_TCP]
    assert dockerhost.candidates({"DOCKER_HOST": dockerhost.LOCALHOST_TCP}, unix=False) == [dockerhost.LOCALHOST_TCP]


def test_reachable_tcp():
    with socket.socket() as srv:
        srv.bind(("127.0.0.1", 0))
        srv.listen(1)
        port = srv.getsockname()[1]
        assert dockerhost.reachable(f"tcp://127.0.0.1:{port}")
    assert not dockerhost.reachable(f"tcp://127.0.0.1:{port}")
    assert not dockerhost.reachable("unix:///no/such/docker.sock")
    assert dockerhost.reachable("ssh://user@h")
    assert not dockerhost.reachable("")


def test_select_falls_through(monkeypatch):
    up = {"tcp://localhost:2375"}
    monkeypatch.setattr(dockerhost, "reachable", lambda u: u in up)
    assert dockerhost.select({"DOCKER_HOST": "tcp://down:2375"}, unix=True) == "tcp://localhost:2375"
    up.clear()
    tried = dockerhost.candidates({"DOCKER_HOST": "tcp://down:2375"}, unix=True, windows=dockerhost.os.name == "nt")
    with pytest.raises(SystemExit) as e:
        dockerhost.select({"DOCKER_HOST": "tcp://down:2375"}, unix=True)
    assert all(f"{c} is not reachable" in str(e.value) for c in tried)


def test_select_warns_when_docker_host_is_skipped(monkeypatch, capsys):
    monkeypatch.setattr(dockerhost, "reachable", lambda u: u == dockerhost.LOCALHOST_TCP)
    assert dockerhost.select({"DOCKER_HOST": "tcp://down:2375"}, unix=True) == dockerhost.LOCALHOST_TCP
    err = capsys.readouterr().err
    assert "tcp://down:2375 is not reachable" in err and dockerhost.LOCALHOST_TCP in err


def test_select_quiet_when_first_candidate_answers(monkeypatch, capsys):
    monkeypatch.setattr(dockerhost, "reachable", lambda u: True)
    assert dockerhost.select({"DOCKER_HOST": "tcp://up:2375"}, unix=True) == "tcp://up:2375"
    assert capsys.readouterr().err == ""


def test_select_dies_loudly_listing_every_candidate(monkeypatch):
    monkeypatch.setattr(dockerhost, "reachable", lambda u: False)
    with pytest.raises(SystemExit) as e:
        dockerhost.select({"DOCKER_HOST": "tcp://down:2375"}, unix=True)
    msg = str(e.value)
    assert msg.startswith("ERROR: no docker daemon reachable") and "tcp://down:2375 is not reachable" in msg
    assert dockerhost.UNIX_SOCKET + " is not reachable" in msg
