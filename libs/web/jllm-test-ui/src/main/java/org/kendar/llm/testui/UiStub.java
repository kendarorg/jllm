package org.kendar.llm.testui;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.kendar.llm.harness.plugin.JllmPlugin;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.plugins.PluginPages;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Canned answers for the UI: the last one given for a method and path. Anything else is a 404. */
public final class UiStub implements UiBackend {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, Response> answers = new LinkedHashMap<>();
    private final List<Request> requests = new ArrayList<>();
    /** What still waits, of the requests to answer late. */
    private final Map<String, List<Runnable>> held = new HashMap<>();
    private final PluginCatalog catalog = PluginCatalog.of(new ServiceRegistry());
    private final PluginPages pages = new PluginPages(catalog);
    private final Map<String, Events> pluginStreams = new HashMap<>();
    /** Of the open chat. */
    private Events stream;
    private String streamPath;
    private int seq;

    public UiStub answer(String method, String path, int status, String json) {
        answers.put(method + " " + path, Response.json(status, json));
        return this;
    }

    /** Keeps the answers to a method and path until the returned call: what the user does meanwhile comes first. */
    public Runnable hold(String method, String path) {
        List<Runnable> waiting = new ArrayList<>();
        held.put(method + " " + path, waiting);
        return () -> {
            held.remove(method + " " + path);
            waiting.forEach(Runnable::run);
        };
    }

    /** Serves the files of the plugin from its class path, by the rules of the web application, and lists what it adds. */
    public UiStub plugin(JllmPlugin plugin) {
        catalog.add(plugin, "classpath");
        catalog.loaded(plugin.id());
        try {
            return answer("GET", "/api/plugins", 200, JSON.writeValueAsString(pages.list()));
        } catch (JsonProcessingException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public byte[] file(String path) {
        try {
            return pages.file(path).body();
        } catch (ApiException e) {
            return null;
        }
    }

    @Override
    public String origin() {
        return "http://ui.test";
    }

    @Override
    public void fetch(Request request, Answer answer) {
        requests.add(request);
        String key = request.method() + " " + request.path();
        Runnable reply = () -> answer.on(answers.getOrDefault(key, Response.json(404, "{\"error\":\"no answer for " + key + "\"}")));
        List<Runnable> waiting = held.get(key);
        if (waiting == null) reply.run();
        else waiting.add(reply);
    }

    @Override
    public Runnable events(String path, Events events) {
        if (path.startsWith("/api/plugins/")) {
            pluginStreams.put(path, events);
            events.open();
            return () -> pluginStreams.remove(path, events);
        }
        streamPath = path;
        stream = events;
        events.open();
        return () -> {
            if (stream == events) stream = null;
        };
    }

    /** Sends the next event of the open chat, numbered as the server does. */
    public void event(String type, String data) {
        send(++seq, type, data);
    }

    /** Sends an event that is never replayed (sequence 0). */
    public void transientEvent(String type, String data) {
        send(0, type, data);
    }

    private void send(int number, String type, String data) {
        if (stream == null) throw new AssertionError("the page has no open event stream");
        stream.event(type, "{\"seq\":" + number + ",\"type\":\"" + type + "\",\"data\":" + data + "}");
    }

    /** Sends an event of a plugin, as its {@code events().push} does. */
    public void push(String plugin, String type, String data) {
        Events to = pluginStreams.get("/api/plugins/" + plugin + "/events");
        if (to == null) throw new AssertionError("the page has no open event stream of " + plugin);
        to.event(type, data);
    }

    /** Drops the event stream, as a server that went away. */
    public void lose() {
        Events lost = stream;
        stream = null;
        lost.lost();
    }

    /** The path of the open event stream, null when there is none. */
    public String streamPath() {
        return stream == null ? null : streamPath;
    }

    /** The bodies sent to a method and path, oldest first. */
    public ArrayNode sent(String method, String path) {
        ArrayNode out = JSON.createArrayNode();
        for (Request r : requests) {
            if (!r.method().equals(method) || !r.path().equals(path)) continue;
            try {
                out.add(r.body() == null ? JSON.nullNode() : JSON.readTree(r.body()));
            } catch (java.io.IOException e) {
                throw new AssertionError("not JSON: " + r.body(), e);
            }
        }
        return out;
    }
}
