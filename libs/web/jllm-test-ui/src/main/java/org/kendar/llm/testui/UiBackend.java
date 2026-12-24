package org.kendar.llm.testui;

import java.util.Map;

/**
 * What answers the requests of the UI under test. The callbacks may be called from any thread: {@link UiRuntime} hands
 * them to the thread of the test.
 */
interface UiBackend extends AutoCloseable {

    record Request(String method, String path, Map<String, String> headers, String body) {
    }

    /** {@code status} 0: the server did not answer. */
    record Response(int status, String contentType, String body) {
        static Response json(int status, String body) {
            return new Response(status, "application/json", body);
        }
    }

    interface Answer {
        void on(Response response);
    }

    /** The receiving side of an event stream. */
    interface Events {
        void open();

        void event(String type, String data);

        void lost();
    }

    /** Scheme, host and port of the page, without a final slash. */
    String origin();

    /** The path the page was loaded from, which the relative addresses start with. */
    default String base() {
        return "/";
    }

    void fetch(Request request, Answer answer);

    /** A static file of a plugin, by its path below the {@link #base}: {@code /plugins/<id>/ui/...}; null when there is none. */
    default byte[] file(String path) {
        return null;
    }

    /** @return closes the stream */
    Runnable events(String path, Events events);

    @Override
    default void close() {
    }
}
