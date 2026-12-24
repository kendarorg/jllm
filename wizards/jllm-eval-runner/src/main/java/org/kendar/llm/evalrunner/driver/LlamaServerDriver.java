package org.kendar.llm.evalrunner.driver;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.job.JobManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The llama.cpp server of {@code eval/jllm-eval/docker} on a remote Docker host with a GPU: {@code up} checks docker,
 * the GPU and the model file (all through docker, on the docker host), deploys one model with one request slot, waits
 * until it answers and reports what it serves; {@code status} reports; {@code down} removes it. The eval never starts or
 * stops this server. Settings come from the form, else from the environment, else from {@code <model>.env}.
 */
final class LlamaServerDriver implements Driver {

    static final String DOCKER_DIR = "eval/jllm-eval/docker";
    static final String CONTAINER = "jllm-eval-llama";
    private static final List<String> OVERRIDES = List.of("MODELS_DIR", "CACHE_DIR", "LLAMA_PORT");
    private static final Pattern ENDPOINT = Pattern.compile("^(tcp|ssh)://(?:[^@/]*@)?([^:/]+)");

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command c, Context context) {
        String docker = Steps.tool("docker", context.env());
        Path dir = context.workspace().resolve(DOCKER_DIR);
        String action = c.value("action");
        String model = c.value("model");
        String host = c.value("dockerHost");
        if (host.isEmpty()) {
            host = context.env().getOrDefault("LLM_DOCKER_HOST", context.env().getOrDefault("DOCKER_HOST", ""));
        }
        if (host.isEmpty()) {
            throw RunnerException.badRequest("Docker host is required (address, user@address, ssh://... or tcp://...)");
        }
        String dockerHost = host.matches("^(ssh|tcp)://.*") ? host : "ssh://" + host;
        Path envFile = dir.resolve(model + ".env");
        if (!Files.isRegularFile(envFile)) {
            throw RunnerException.badRequest(context.workspace().relative(envFile) + " not found");
        }
        Map<String, String> cfg = new LinkedHashMap<>(JllmEvalDriver.readEnvFile(envFile));
        Map<String, String> form = Map.of("MODELS_DIR", c.value("modelsDir"), "CACHE_DIR", c.value("cacheDir"),
                "LLAMA_PORT", c.value("port"));
        for (String name : OVERRIDES) {
            String v = form.get(name).isEmpty() ? context.env().getOrDefault(name, "") : form.get(name);
            if (!v.isEmpty()) {
                cfg.put(name, v);
            }
        }
        String cache = cfg.getOrDefault("CACHE_DIR", "");
        if (cache.isEmpty() || !cache.startsWith(cfg.getOrDefault("MODELS_DIR", ""))) {
            cfg.put("CACHE_DIR", cfg.getOrDefault("MODELS_DIR", "") + "/cache");
        }
        String addr = c.value("hostAddr").isEmpty() ? context.env().getOrDefault("HOST_ADDR", "") : c.value("hostAddr");
        if (addr.isEmpty()) {
            Matcher m = ENDPOINT.matcher(dockerHost);
            addr = m.find() ? m.group(2) : "localhost";
        }
        String port = cfg.getOrDefault("LLAMA_PORT", "8080").isEmpty() ? "8080" : cfg.get("LLAMA_PORT");
        Map<String, String> env = new LinkedHashMap<>(cfg);
        env.put("DOCKER_HOST", dockerHost);
        List<String> compose = Steps.cmd(docker, "compose", "--env-file", envFile.toString());
        String image = cfg.getOrDefault("LLAMA_IMAGE", "");
        String base = "http://" + addr + ":" + port;
        String finalAddr = addr;

        String display = Steps.lines(
                "# " + action + " " + model + " on DOCKER_HOST=" + dockerHost + " (server at " + base + ")",
                "# " + model + ".env: file=" + cfg.get("MODEL_FILE") + " alias=" + cfg.get("MODEL_ALIAS") + " context="
                        + cfg.get("CTX_TOKENS") + " image=" + image + " models=" + cfg.get("MODELS_DIR") + " (paths on the docker host)",
                "up".equals(action) ? "docker info; GPU check (nvidia-smi in the image); model file check; "
                        + Steps.show(Steps.cmd(docker, "compose", "--env-file", model + ".env", "pull")) + "; "
                        + Steps.show(Steps.cmd(docker, "compose", "--env-file", model + ".env", "up", "-d", "--force-recreate"))
                        + "; wait for " + base + "/health; report" : "",
                "status".equals(action) ? "docker info; report " + base + "/v1/models and /props" : "",
                "down".equals(action) ? "docker info; " + Steps.show(Steps.cmd(docker, "compose", "--env-file", model + ".env", "down")) : "");

        return new Plan(display, Map.of("DOCKER_HOST", dockerHost), job -> {
            job.log("== 1. Docker (" + dockerHost + ")");
            if (job.exec(List.of(docker, "compose", "version"), dir, env) != 0) {
                job.log("ERROR: the 'docker compose' plugin is missing on this machine");
                return 1;
            }
            JobManager.Captured info = job.capture(List.of(docker, "info"), dir, env);
            if (info.exitCode() != 0) {
                job.log("ERROR: cannot reach the docker daemon (DOCKER_HOST=" + dockerHost + "). Is it running, is ssh/tcp access set up?");
                return 1;
            }
            job.log("daemon at " + finalAddr);
            if (!Pattern.compile("(?is)runtimes:.*nvidia").matcher(info.output()).find()) {
                job.log("WARNING: the daemon lists no nvidia runtime. On the docker host install nvidia-container-toolkit"
                        + " (Linux) or enable GPU support (Docker Desktop, WSL2).");
            }
            switch (action) {
                case "down" -> {
                    return job.exec(Steps.cmd(compose, "down"), dir, env);
                }
                case "status" -> {
                    report(job, base, cfg, model);
                    return 0;
                }
                default -> {
                    return up(job, docker, compose, dir, env, cfg, image, base, model);
                }
            }
        });
    }

    private static int up(JobManager.JobContext job, String docker, List<String> compose, Path dir, Map<String, String> env,
                          Map<String, String> cfg, String image, String base, String model) throws InterruptedException {
        job.log("== 2. GPU on the docker host (checked through docker; pulls the image if needed)");
        JobManager.Captured gpu = job.capture(Steps.cmd(docker, "run", "--rm", "--gpus", "all", "--entrypoint", "nvidia-smi",
                image, "--query-gpu=name,memory.total", "--format=csv,noheader"), dir, env);
        if (gpu.exitCode() != 0) {
            job.log("ERROR: a container could not use the GPU on the docker host. Check the NVIDIA driver and the"
                    + " container GPU support on that host.");
            return 1;
        }
        job.log("GPU: " + (gpu.lines().isEmpty() ? "?" : gpu.lines().get(0)));

        job.log("== 3. Model file on the docker host");
        String models = cfg.get("MODELS_DIR");
        String file = cfg.get("MODEL_FILE");
        JobManager.Captured ls = job.capture(Steps.cmd(docker, "run", "--rm", "-v", models + ":/models:ro", "--entrypoint",
                "ls", image, "-lh", "/models/" + file), dir, env);
        if (ls.exitCode() != 0) {
            job.log("ERROR: not found: " + models + "/" + file + " (a path on the docker host). Set Models folder to the"
                    + " folder with the .gguf files, or download it on the docker host, e.g.:");
            job.log("  pip install -U huggingface_hub; huggingface-cli download <repo-with-" + file + "> " + file
                    + " --local-dir <folder>");
            return 1;
        }
        job.log("found " + models + "/" + file);

        job.log("== 4. Deploy (one model, one request slot)");
        if (job.exec(Steps.cmd(compose, "pull"), dir, env) != 0
                || job.exec(Steps.cmd(compose, "up", "-d", "--force-recreate"), dir, env) != 0) {
            job.log("ERROR: docker compose failed");
            return 1;
        }

        job.log("== 5. Waiting for the model to load (a 27B model can take minutes)");
        boolean ready = false;
        for (int i = 0; i < 120 && !ready; i++) {
            ready = Http.get(base + "/health", Map.of(), 5).status() == 200;
            if (!ready) {
                job.sleep(5000);
            }
        }
        if (!ready) {
            job.exec(List.of(docker, "logs", "--tail", "30", CONTAINER), dir, env);
            job.log("ERROR: no answer from " + base + "/health in 10 minutes. If the container is fine, open the port in"
                    + " the firewall of the docker host.");
            return 1;
        }
        job.log("server is ready");
        report(job, base, cfg, model);
        return 0;
    }

    private static void report(JobManager.JobContext job, String base, Map<String, String> cfg, String model)
            throws InterruptedException {
        job.log("== What the server reports");
        Http.Answer models = Http.get(base + "/v1/models", Map.of(), 10);
        Http.Answer props = Http.get(base + "/props", Map.of(), 10);
        String id = models.json().path("data").path(0).path("id").asText("?");
        JsonNode p = props.json();
        String nctx = p.path("default_generation_settings").path("n_ctx").asText("?");
        String slots = p.path("total_slots").asText("?");
        if (models.status() != 200 || props.status() != 200) {
            job.log("WARNING: could not read the server properties from " + base);
        }
        job.log("model id: " + id + "   n_ctx: " + nctx + "   slots: " + slots);
        if (!id.equals(cfg.get("MODEL_ALIAS"))) {
            job.log("WARNING: id differs from the expected alias '" + cfg.get("MODEL_ALIAS") + "'");
        }
        if (!"1".equals(slots) && !"?".equals(slots)) {
            job.log("WARNING: " + slots + " slots: cache results will be flagged unreliable (need 1)");
        }
        job.log("Next, for jllm-eval: a preset (or the form) with TARGET_PROVIDER=llamacpp, TARGET_BASE=" + base
                + ", TARGET_MODEL=" + id + ", TARGET_CTX_TOKENS=" + nctx + " (not more than n_ctx)"
                + ("small".equals(model) ? "; a small model" : "") + ".");
    }
}
