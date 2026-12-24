package org.kendar.llm.testui;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyExecutable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Runs the shipped scripts of {@code /static} in GraalJS, with the browser globals of {@code ui/web-api.js} and the
 * event loop here: everything runs on the thread of the test. The clock stands still unless {@link #advance} moves it;
 * a live runtime (a real server behind it) follows the wall clock.
 *
 * <p>The scripts of {@code /static} come from the class path, as in {@code jllm-web}; a module without them, such as a
 * plugin, gets those of the {@code jllm-web} folder of the source tree around the working directory. The scripts of a
 * plugin come from the backend, at the address they have in the browser: from its class path ({@link UiStub#plugin}) or
 * from a running server ({@link UiHttp}).
 *
 * <p>What the scripts log as an error, and promises rejected without a handler, fail the test on {@link #close}.
 */
public class UiRuntime implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long LIVE_TIMEOUT_MS = 30_000;
    /** Shared: the scripts are parsed once for all the tests. */
    private static final Engine ENGINE = Engine.newBuilder("js").option("engine.WarnInterpreterOnly", "false").build();

    /** The own scripts of this module, which import each other. */
    private static final List<String> OWN = List.of("/ui/web-api.js", "/ui/dom.js", "/ui/linkedom/worker.js");
    private static final String SHIPPED = "jllm-web/src/main/resources";
    /** The folder with {@link #OWN} when this module is a jar: a script is imported from a file. */
    private static Path unpacked;

    private record Timer(int id, long due, long every, Value fn) {
    }

    final Context js;
    private final UiBackend backend;
    /** Real: the scripts import each other by their real paths. */
    private final Path shipped;
    private final UiFiles files;
    private final boolean live;
    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final PriorityQueue<Timer> timers = new PriorityQueue<>(Comparator.comparingLong(Timer::due).thenComparingInt(Timer::id));
    private final Map<Integer, Runnable> streams = new HashMap<>();
    private final List<String> errors = new ArrayList<>();
    private long now;
    private int ids;

    public UiRuntime(UiBackend backend, boolean live) {
        this.backend = backend;
        this.live = live;
        try {
            shipped = Path.of(locate("/static/main.js")).getParent().toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        files = new UiFiles(shipped, backend);
        js = Context.newBuilder("js").engine(ENGINE)
                .allowHostAccess(HostAccess.EXPLICIT)
                .allowIO(IOAccess.newBuilder().fileSystem(files).build())
                .allowExperimentalOptions(true)
                .option("js.unhandled-rejections", "handler")
                .option("js.text-encoding", "true")
                .build();
        js.getBindings("js").putMember("__host", new Host());
        js.eval("js", "Graal.setUnhandledPromiseRejectionHandler(e => __host.log('error', 'unhandled rejection: ' + (e && e.stack || e)))");
        load("/ui/web-api.js");
    }

    /** What the scripts may call. */
    public final class Host {

        @HostAccess.Export
        public void log(String level, String text) {
            if (level.equals("error")) errors.add(text);
        }

        @HostAccess.Export
        public int timer(Value fn, long ms, boolean repeat) {
            long wait = Math.max(ms, repeat ? 1 : 0);
            timers.add(new Timer(++ids, now() + wait, repeat ? wait : 0, fn));
            return ids;
        }

        @HostAccess.Export
        public void clearTimer(int id) {
            timers.removeIf(t -> t.id() == id);
        }

        @HostAccess.Export
        public String atob(String base64) {
            return new String(Base64.getDecoder().decode(base64), StandardCharsets.ISO_8859_1);
        }

        @HostAccess.Export
        public String origin() {
            return backend.origin();
        }

        @HostAccess.Export
        public String base() {
            return backend.base();
        }

        @HostAccess.Export
        public void fetch(String method, String url, String headers, String body, Value done) throws IOException {
            Map<String, String> h = JSON.readValue(headers, new TypeReference<>() {
            });
            backend.fetch(new UiBackend.Request(method, path(url), h, body),
                    r -> tasks.add(() -> done.executeVoid(r.status(), r.contentType(), r.body())));
        }

        @HostAccess.Export
        public int openEvents(String url, Value sink) {
            int id = ++ids;
            streams.put(id, backend.events(path(url), new UiBackend.Events() {
                @Override
                public void open() {
                    tasks.add(() -> sink.executeVoid("open", null, null));
                }

                @Override
                public void event(String type, String data) {
                    tasks.add(() -> sink.executeVoid("event", type, data));
                }

                @Override
                public void lost() {
                    tasks.add(() -> sink.executeVoid("lost", null, null));
                }
            }));
            return id;
        }

        @HostAccess.Export
        public void closeEvents(int id) {
            Runnable close = streams.remove(id);
            if (close != null) close.run();
        }

        private String path(String url) {
            if (url.startsWith(backend.origin())) return url.substring(backend.origin().length());
            if (url.startsWith("http:") || url.startsWith("https:")) throw new IllegalArgumentException("Not a request to the server of the page: " + url);
            return url.startsWith("/") ? url : backend.base() + url;
        }
    }

    // ---- modules

    private static URI locate(String resource) {
        URL url = UiRuntime.class.getResource(resource);
        try {
            if (url != null && url.getProtocol().equals("file")) return url.toURI();
        } catch (URISyntaxException e) {
            throw new AssertionError(e);
        }
        if (OWN.contains(resource)) return unpack().resolve(resource.substring(1)).toUri();
        Path from = Path.of("").toAbsolutePath();
        for (Path dir = from; dir != null; dir = dir.getParent()) {
            Path file = dir.resolve(SHIPPED + resource);
            if (Files.isRegularFile(file)) return file.toUri();
        }
        throw new AssertionError("no " + resource + " on the class path, nor in " + SHIPPED + " of a folder above " + from);
    }

    private static synchronized Path unpack() {
        if (unpacked != null) return unpacked;
        try {
            Path dir = Files.createTempDirectory("jllm-test-ui");
            dir.toFile().deleteOnExit();
            for (String name : OWN) {
                Path file = dir.resolve(name.substring(1));
                for (Path d : List.of(file.getParent().getParent(), file.getParent())) {
                    Files.createDirectories(d);
                    if (!d.equals(dir)) d.toFile().deleteOnExit();
                }
                try (InputStream in = UiRuntime.class.getResourceAsStream(name)) {
                    Files.copy(in, file);
                }
                file.toFile().deleteOnExit();
            }
            return unpacked = dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Imports a module given by its class path name, {@code /static/store.js}, or one of a plugin, {@code /static/plugins/<id>/ui/a.js}. */
    public final Value load(String resource) {
        // locate says where it looked for a file that is missing
        URI module = resource.startsWith("/static/plugins/") ? shipped.resolve(resource.substring("/static/".length())).toUri()
                : locate(resource);
        return await(js.eval("js", "u => import(u)").execute(module.toString()));
    }

    /** Calls the JS function {@code fn} with the exports of a shipped module, and waits for its promise if it returns one. */
    public final Value call(String module, String fn) {
        Value m = load("/static/" + module);
        Value r = await(js.eval("js", "(" + fn + ")").execute(m));
        settle();
        return r;
    }

    /** As {@link #call}, with the result read as JSON. */
    public final JsonNode json(String module, String fn) {
        Value r = js.eval("js", "v => JSON.stringify(v) ?? 'null'").execute(call(module, fn));
        try {
            return JSON.readTree(r.asString());
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private Value await(Value v) {
        if (!v.canInvokeMember("then")) return v;
        Value[] result = new Value[1];
        String[] failure = new String[1];
        js.eval("js", "(p, ok, no) => { p.then(v => ok(v), e => no(e instanceof Error ? e + '\\n' + e.stack : String(e))); }").execute(v,
                (ProxyExecutable) a -> result[0] = a[0],
                (ProxyExecutable) a -> failure[0] = a[0].asString());
        until("the promise is settled", () -> result[0] != null || failure[0] != null);
        if (failure[0] != null) throw new AssertionError("rejected: " + failure[0]);
        return result[0];
    }

    // ---- event loop

    private long now() {
        return live ? System.nanoTime() / 1_000_000 : now;
    }

    /** Runs what is ready: answers, events and due timers, and what they cause. */
    public final void settle() {
        for (int i = 0; i < 100_000; i++) {
            Runnable task = tasks.poll();
            if (task == null) {
                Timer t = timers.peek();
                if (t == null || t.due() > now()) return;
                timers.poll();
                if (t.every() > 0) timers.add(new Timer(t.id(), t.due() + t.every(), t.every(), t.fn()));
                task = () -> t.fn().executeVoid();
            }
            task.run();
        }
        throw new AssertionError("the page never comes to rest");
    }

    /** Moves the clock, running every timer at its own time. */
    public final void advance(long ms) {
        if (live) throw new IllegalStateException("a live page follows the wall clock");
        settle();
        long end = now + ms;
        while (!timers.isEmpty() && timers.peek().due() <= end) {
            now = Math.max(now, timers.peek().due());
            settle();
        }
        now = end;
    }

    /** Waits for the condition; without a real server there is nothing to wait for, and it must hold at once. */
    public final void until(String what, BooleanSupplier condition) {
        long end = System.currentTimeMillis() + LIVE_TIMEOUT_MS;
        while (true) {
            settle();
            if (condition.getAsBoolean()) return;
            if (!live || System.currentTimeMillis() > end) throw new AssertionError("not reached: " + what + describe());
            try {
                Runnable next = tasks.poll(20, TimeUnit.MILLISECONDS);
                if (next != null) next.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /** What the scripts logged as an error until now, for a test that expects it: it fails the test no more. */
    public final List<String> takeErrors() {
        settle();
        List<String> out = List.copyOf(errors);
        errors.clear();
        return out;
    }

    /** Added to the message of a failed wait. */
    String describe() {
        return errors.isEmpty() ? "" : "\nerrors: " + errors;
    }

    @Override
    public void close() {
        List.copyOf(streams.values()).forEach(Runnable::run);
        backend.close();
        js.close(true);
        files.close();
        if (!errors.isEmpty()) throw new AssertionError("errors in the scripts: " + String.join("\n", errors));
    }
}
