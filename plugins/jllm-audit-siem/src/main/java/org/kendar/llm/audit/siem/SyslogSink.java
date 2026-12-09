package org.kendar.llm.audit.siem;

import org.kendar.llm.harness.audit.AuditRecord;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Syslog, RFC 5424. TCP and TLS use octet-counting framing (RFC 6587); UDP sends one datagram per record (records
 * longer than the path MTU may be lost: prefer TCP or TLS). The message is the record as JSON, structured data is
 * {@code [jllm@32473 id="..." chat="..."]}.
 */
public final class SyslogSink implements SiemSink {

    public enum Transport {UDP, TCP, TLS}

    private static final int FACILITY_AUTH = 13; // authpriv
    private static final int SEVERITY_INFO = 6;

    private final Transport transport;
    private final String host;
    private final int port;
    private final String appName;
    private final String hostname;
    private Socket socket;
    private OutputStream out;

    public SyslogSink(Transport transport, String host, int port, String appName) {
        this.transport = transport;
        this.host = host;
        this.port = port;
        this.appName = appName == null ? "jllm" : appName;
        this.hostname = localName();
    }

    /** The RFC 5424 line of a record (no framing). */
    static String format(AuditRecord r, String appName, String fallbackHost) {
        String h = r.node() != null && !r.node().isBlank() ? r.node() : fallbackHost;
        int pri = FACILITY_AUTH * 8 + SEVERITY_INFO;
        String sd = "[jllm@32473 id=\"" + esc(r.id()) + "\"" + (r.chatId() == null ? "" : " chat=\"" + esc(r.chatId()) + "\"") + "]";
        return "<" + pri + ">1 " + r.at() + " " + token(h) + " " + token(appName) + " - " + token(r.action()) + " " + sd
                + " " + Json.text(Json.node(r));
    }

    @Override
    public synchronized void send(List<AuditRecord> batch) throws IOException {
        try {
            if (transport == Transport.UDP) {
                try (DatagramSocket s = new DatagramSocket()) {
                    InetAddress a = InetAddress.getByName(host);
                    for (AuditRecord r : batch) {
                        byte[] b = format(r, appName, hostname).getBytes(StandardCharsets.UTF_8);
                        s.send(new DatagramPacket(b, b.length, a, port));
                    }
                }
                return;
            }
            if (socket == null || socket.isClosed()) connect();
            for (AuditRecord r : batch) {
                byte[] b = format(r, appName, hostname).getBytes(StandardCharsets.UTF_8);
                out.write((b.length + " ").getBytes(StandardCharsets.US_ASCII));
                out.write(b);
            }
            out.flush();
        } catch (IOException e) {
            closeSocket();
            throw e;
        }
    }

    private void connect() throws IOException {
        SocketFactory f = transport == Transport.TLS ? SSLSocketFactory.getDefault() : SocketFactory.getDefault();
        socket = f.createSocket(host, port);
        socket.setSoTimeout(30_000);
        socket.setKeepAlive(true);
        out = socket.getOutputStream();
    }

    private void closeSocket() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
        socket = null;
        out = null;
    }

    @Override
    public synchronized void close() {
        closeSocket();
    }

    private static String token(String s) {
        if (s == null || s.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(c > 32 && c < 127 ? c : '_');
        return sb.length() > 48 ? sb.substring(0, 48) : sb.toString();
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("]", "\\]");
    }

    private static String localName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            return "-";
        }
    }
}
