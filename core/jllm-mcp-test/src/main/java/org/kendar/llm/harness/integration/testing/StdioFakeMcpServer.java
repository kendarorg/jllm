package org.kendar.llm.harness.integration.testing;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A stdio MCP server run as a child JVM (no dependency on {@code sh}): answers {@code initialize}, {@code tools/list}
 * (one tool, {@code echo}) and {@code tools/call} (text {@code hi}), line by line. Modes (first argument):
 * <ul>
 *   <li>none: serve until stdin closes;</li>
 *   <li>{@code exit}: exit at once, before answering;</li>
 *   <li>{@code crash}: exit on the first {@code tools/call};</li>
 *   <li>{@code once <marker>}: as {@code crash}, but when the marker file exists exit at once (a restart fails);</li>
 *   <li>{@code hang}: read requests and never answer.</li>
 * </ul>
 */
public final class StdioFakeMcpServer {

    private static final Pattern ID = Pattern.compile("\"id\":(\\d+)");

    private StdioFakeMcpServer() {
    }

    /** The {@code java} arguments (after the executable) that start this server in {@code mode}. */
    public static List<String> args(String... mode) {
        List<String> out = new ArrayList<>(List.of("-cp", System.getProperty("java.class.path"),
                StdioFakeMcpServer.class.getName()));
        out.addAll(List.of(mode));
        return out;
    }

    /** The {@code java} executable of the running JVM. */
    public static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "" : args[0];
        if (mode.equals("exit")) return;
        if (mode.equals("once")) {
            Path marker = Path.of(args[1]);
            if (Files.exists(marker)) System.exit(3);
            Files.createFile(marker);
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line; (line = in.readLine()) != null; ) {
            if (mode.equals("hang")) continue;
            Matcher id = ID.matcher(line);
            if (!id.find()) continue; // a notification
            if (line.contains("\"tools/call\"")) {
                if (mode.equals("crash") || mode.equals("once")) System.exit(1);
                reply(id.group(1), "{\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}");
            } else if (line.contains("\"tools/list\"")) {
                reply(id.group(1), "{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo\","
                        + "\"inputSchema\":{\"type\":\"object\"}}]}");
            } else {
                reply(id.group(1), "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{}}");
            }
        }
    }

    private static void reply(String id, String result) {
        System.out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}");
        System.out.flush();
    }
}
