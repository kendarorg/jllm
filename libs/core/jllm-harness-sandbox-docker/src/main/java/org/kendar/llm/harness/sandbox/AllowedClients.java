package org.kendar.llm.harness.sandbox;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

/** Validation of {@code sandbox.docker.allowedClients} (CIDRs) and {@code bindAddress} (one IP). */
final class AllowedClients {
    private AllowedClients() {
    }

    /**
     * @return the CIDRs joined by commas, for {@code JLLM_ALLOWED_CLIENTS}; empty when the list is empty (all allowed)
     * @throws SandboxUnavailableException an entry is not an IP address with an optional prefix length
     */
    static String join(List<String> cidrs) {
        if (cidrs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String raw : cidrs) {
            if (raw == null || raw.isBlank()) continue;
            String c = raw.strip();
            int slash = c.indexOf('/');
            String ip = slash < 0 ? c : c.substring(0, slash);
            InetAddress a = literal(ip, "sandbox.docker.allowedClients entry '" + raw + "'");
            if (slash >= 0) {
                int max = a.getAddress().length * 8;
                try {
                    int len = Integer.parseInt(c.substring(slash + 1));
                    if (len < 0 || len > max) throw new NumberFormatException();
                } catch (NumberFormatException e) {
                    throw new SandboxUnavailableException("Invalid prefix length in sandbox.docker.allowedClients entry '"
                            + raw + "' (0-" + max + ")");
                }
            }
            if (sb.length() > 0) sb.append(',');
            sb.append(c);
        }
        return sb.toString();
    }

    /** The address to publish the port on: {@code bind} when set, else all interfaces (remote) or loopback. */
    static String bind(String bind, boolean remote) {
        if (bind == null || bind.isBlank()) return remote ? "0.0.0.0" : "127.0.0.1";
        String b = bind.strip();
        literal(b.startsWith("[") && b.endsWith("]") ? b.substring(1, b.length() - 1) : b, "sandbox.docker.bindAddress");
        return b;
    }

    static boolean isAllInterfaces(String bind) {
        return bind.equals("0.0.0.0") || bind.equals("::") || bind.equals("[::]");
    }

    private static InetAddress literal(String ip, String what) {
        // only literals: InetAddress.getByName would resolve a host name
        if (!ip.matches("[0-9.]+") && !ip.contains(":")) {
            throw new SandboxUnavailableException(what + " is not an IP address");
        }
        try {
            return InetAddress.getByName(ip.toLowerCase(Locale.ROOT));
        } catch (UnknownHostException e) {
            throw new SandboxUnavailableException(what + " is not an IP address");
        }
    }
}
