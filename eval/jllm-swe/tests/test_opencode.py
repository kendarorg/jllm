import io
import json
import tarfile

from jllm_swe import opencode


def spec(**kw):
    return opencode.OpenCodeSpec("Qwen4-35B-A3B", "http://host:8080/v1", **kw)


def test_config_declares_endpoint_without_a_key_value():
    cfg = opencode.build_config(spec())
    prov = cfg["provider"][opencode.PROVIDER_ID]
    assert prov["options"]["baseURL"] == "http://host:8080/v1"
    assert prov["options"]["apiKey"] == "{env:" + opencode.KEY_ENV + "}"
    assert cfg["model"] == "endpoint/Qwen4-35B-A3B"
    assert cfg["permission"]["webfetch"] == "deny" and cfg["permission"]["task"] == "deny"
    assert cfg["autoupdate"] is False


def test_run_env_carries_key_only_in_its_variable():
    env = opencode.run_env(spec(), "secret")
    assert env[opencode.KEY_ENV] == "secret"
    assert "secret" not in env["OPENCODE_CONFIG_CONTENT"]
    assert env["HOME"] == opencode.HOME_DIR
    assert opencode.run_env(spec(), "")[opencode.KEY_ENV] == "none"


def test_command_reads_the_issue_from_a_file():
    cmd = opencode.command(spec())
    assert "cat " + opencode.PROMPT_FILE in cmd and "--format json" in cmd and "-m endpoint/Qwen4-35B-A3B" in cmd


def test_parse_events_sums_step_finish_tokens():
    lines = [
        {"type": "step_start", "part": {"type": "step-start"}},
        {"type": "step_finish", "part": {"type": "step-finish", "tokens": {"input": 10, "output": 4, "reasoning": 2, "cache": {"read": 7, "write": 1}}}},
        {"type": "step_finish", "part": {"type": "step-finish", "tokens": {"input": 5, "output": 1, "cache": {"read": 3, "write": 0}}}},
    ]
    text = "\n".join(json.dumps(x) for x in lines) + "\nnot json\n"
    assert opencode.parse_events(text) == {"input": 15, "output": 5, "reasoning": 2, "cache_read": 10, "cache_creation": 1, "steps": 2}


def test_ensure_binary_repacks_the_release_archive(tmp_path):
    gz = tmp_path / "opencode-latest-download-linux-x64.tar.gz"
    with tarfile.open(gz, "w:gz") as t:
        data = b"#!/bin/sh\n"
        info = tarfile.TarInfo("opencode")
        info.size = len(data)
        t.addfile(info, io.BytesIO(data))
    out, digest = opencode.ensure_binary(tmp_path, "latest/download")  # cached archive: no download
    with tarfile.open(out) as t:
        assert t.getnames() == ["opencode/opencode"] and t.getmember("opencode/opencode").mode == 0o755
    assert len(digest) == 64
