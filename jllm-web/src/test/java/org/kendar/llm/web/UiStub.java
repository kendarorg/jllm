package org.kendar.llm.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Canned answers for the UI: the last one given for a method and path. Anything else is a 404. */
final class UiStub implements UiBackend {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, Response> answers = new LinkedHashMap<>();
    private final List<Request> requests = new ArrayList<>();
    private Events stream;
    private String streamPath;
    private int seq;

    UiStub answer(String method, String path, int status, String json) {
        answers.put(method + " " + path, Response.json(status, json));
        return this;
    }

    @Override
    public String origin() {
        return "http://ui.test";
    }

    @Override
    public void fetch(Request request, Answer answer) {
        requests.add(request);
        answer.on(answers.getOrDefault(request.method() + " " + request.path(),
                Response.json(404, "{\"error\":\"no answer for " + request.method() + " " + request.path() + "\"}")));
    }

    @Override
    public Runnable events(String path, Events events) {
        streamPath = path;
        stream = events;
        events.open();
        return () -> {
            if (stream == events) stream = null;
        };
    }

    /** Sends the next event of the open chat, numbered as the server does. */
    void event(String type, String data) {
        send(++seq, type, data);
    }

    /** Sends an event that is never replayed (sequence 0). */
    void transientEvent(String type, String data) {
        send(0, type, data);
    }

    private void send(int number, String type, String data) {
        if (stream == null) throw new AssertionError("the page has no open event stream");
        stream.event(type, "{\"seq\":" + number + ",\"type\":\"" + type + "\",\"data\":" + data + "}");
    }

    /** Drops the event stream, as a server that went away. */
    void lose() {
        Events lost = stream;
        stream = null;
        lost.lost();
    }

    /** The path of the open event stream, null when there is none. */
    String streamPath() {
        return stream == null ? null : streamPath;
    }

    /** The bodies sent to a method and path, oldest first. */
    ArrayNode sent(String method, String path) {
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
