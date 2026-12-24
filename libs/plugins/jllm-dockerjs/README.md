# jllm-dockerjs

Container script engine for `run_js` (see `docs/guides/js.md`, `PROTOCOL.md`).

## Real-Docker integration tests

`ContainerScriptEngineDockerIT` and `ContainerScriptEngineDockerScenariosIT` need a Docker daemon and the sandbox image.
They are not part of the default build (`mvn test` does not run `*IT`). One command runs them:

    mvn -Pdocker-it -pl libs/plugins/jllm-dockerjs -am verify

- Daemon: `DOCKER_HOST`, then `tcp://localhost:2375`, then `/var/run/docker.sock` (Linux); without a daemon the tests skip.
- Image: `-Djllm.dockerjs.image=<name>`, else env `JLLM_DOCKERJS_IMAGE`, else `jllm-sandbox:jsrunner-test`. If the daemon
  does not have it, the tests build it from `docker/sandbox` (native image, a few minutes, once per JVM); later runs reuse it.
- Add `-Djacoco.skip=true` to skip coverage. Remove the image with `docker rmi jllm-sandbox:jsrunner-test`.
