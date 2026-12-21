package org.kendar.llm.snapshot;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * {@link BlobStore} on an S3-compatible bucket (AWS S3, MinIO, Cloudflare R2, Wasabi...) through its REST API, signed
 * with AWS Signature Version 4; no SDK. Objects are {@code <prefix><name>}. Uses PUT, GET, DELETE and
 * ListObjectsV2.
 */
final class S3BlobStore implements BlobStore {

    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private final S3Config config;
    private final HttpClient http;

    S3BlobStore(S3Config config) {
        this.config = config;
        this.http = HttpClient.newBuilder().connectTimeout(config.timeout()).build();
    }

    private String key(String name) {
        return config.prefix() + name;
    }

    // ── requests ──────────────────────────────────────────────────────────────

    private record Response(int status, byte[] body, InputStream stream) {
        String text() {
            return body == null ? "" : new String(body, StandardCharsets.UTF_8);
        }
    }

    /** Path-style: {@code <endpoint>/<bucket>/<key>}; virtual-hosted: {@code <bucket>.<endpoint host>/<key>}. */
    private URI uri(String objectKey, Map<String, String> query) {
        URI base = URI.create(config.endpoint());
        String host = config.pathStyle() ? base.getRawAuthority() : config.bucket() + "." + base.getRawAuthority();
        String path = (config.pathStyle() ? "/" + encode(config.bucket(), false) : "") + "/"
                + (objectKey == null ? "" : encode(objectKey, true));
        String q = canonicalQuery(query);
        return URI.create(base.getScheme() + "://" + host + path + (q.isEmpty() ? "" : "?" + q));
    }

    private Response send(String method, String objectKey, Map<String, String> query, Path body, byte[] bytes,
                          boolean stream) throws IOException {
        URI uri = uri(objectKey, query);
        String payloadHash = body != null ? sha256(body) : bytes != null ? hex(sha256(bytes)) : EMPTY_SHA256;
        String date = AMZ_DATE.format(Instant.now());
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(config.transferTimeout());
        Map<String, String> headers = new TreeMap<>();
        headers.put("host", uri.getRawAuthority());
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", date);
        if (config.sessionToken() != null && !config.sessionToken().isBlank()) {
            headers.put("x-amz-security-token", config.sessionToken());
        }
        String signed = String.join(";", headers.keySet());
        StringBuilder canonical = new StringBuilder();
        canonical.append(method).append('\n').append(uri.getRawPath()).append('\n')
                .append(uri.getRawQuery() == null ? "" : uri.getRawQuery()).append('\n');
        headers.forEach((k, v) -> canonical.append(k).append(':').append(v.strip()).append('\n'));
        canonical.append('\n').append(signed).append('\n').append(payloadHash);
        String day = date.substring(0, 8);
        String scope = day + "/" + config.region() + "/s3/aws4_request";
        String toSign = "AWS4-HMAC-SHA256\n" + date + "\n" + scope + "\n" + hex(sha256(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        byte[] k = hmac(("AWS4" + config.secretKey()).getBytes(StandardCharsets.UTF_8), day);
        k = hmac(k, config.region());
        k = hmac(k, "s3");
        k = hmac(k, "aws4_request");
        String signature = hex(hmac(k, toSign));
        b.header("Authorization", "AWS4-HMAC-SHA256 Credential=" + config.accessKey() + "/" + scope
                + ", SignedHeaders=" + signed + ", Signature=" + signature);
        headers.forEach((h, v) -> {
            if (!h.equals("host")) b.header(h, v);
        });
        HttpRequest.BodyPublisher pub = body != null ? HttpRequest.BodyPublishers.ofFile(body)
                : bytes != null ? HttpRequest.BodyPublishers.ofByteArray(bytes) : HttpRequest.BodyPublishers.noBody();
        b.method(method, pub);
        try {
            if (stream) {
                HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (r.statusCode() / 100 == 2) return new Response(r.statusCode(), null, r.body());
                try (InputStream in = r.body()) {
                    return new Response(r.statusCode(), in.readAllBytes(), null);
                }
            }
            HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Response(r.statusCode(), r.body(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    private IOException failure(String what, Response r) {
        String code = r.text().replaceAll("(?s).*<Code>([^<]*)</Code>.*", "$1");
        return new IOException("S3 " + what + " failed: HTTP " + r.status() + (code.length() < 80 && !code.isBlank() ? " " + code : ""));
    }

    // ── BlobStore ─────────────────────────────────────────────────────────────

    @Override
    public void put(String name, Path file) throws IOException {
        Response r = send("PUT", key(name), Map.of(), file, null, false);
        if (r.status() / 100 != 2) throw failure("PUT " + name, r);
    }

    @Override
    public void put(String name, byte[] content) throws IOException {
        Response r = send("PUT", key(name), Map.of(), null, content, false);
        if (r.status() / 100 != 2) throw failure("PUT " + name, r);
    }

    @Override
    public InputStream get(String name) throws IOException {
        Response r = send("GET", key(name), Map.of(), null, null, true);
        if (r.status() == 404) throw new NoSuchFileException(name);
        if (r.status() / 100 != 2) throw failure("GET " + name, r);
        return r.stream();
    }

    @Override
    public List<Blob> list(String prefix) throws IOException {
        List<Blob> out = new ArrayList<>();
        for (Element c : listPages(prefix, null, "Contents")) {
            String k = text(c, "Key");
            out.add(new Blob(k.substring(config.prefix().length()), Long.parseLong(text(c, "Size")),
                    Instant.parse(text(c, "LastModified")).toEpochMilli()));
        }
        return out;
    }

    @Override
    public List<String> children(String prefix) throws IOException {
        List<String> out = new ArrayList<>();
        String full = config.prefix() + prefix;
        for (Element c : listPages(prefix, "/", "CommonPrefixes")) {
            String p = text(c, "Prefix");
            String child = p.substring(full.length());
            if (child.endsWith("/")) child = child.substring(0, child.length() - 1);
            if (!child.isEmpty()) out.add(child);
        }
        return out;
    }

    private List<Element> listPages(String prefix, String delimiter, String element) throws IOException {
        List<Element> out = new ArrayList<>();
        String token = null;
        do {
            Map<String, String> q = new TreeMap<>();
            q.put("list-type", "2");
            q.put("prefix", config.prefix() + prefix);
            if (delimiter != null) q.put("delimiter", delimiter);
            if (token != null) q.put("continuation-token", token);
            Response r = send("GET", null, q, null, null, false);
            if (r.status() / 100 != 2) throw failure("LIST " + prefix, r);
            Document d = parse(r.body());
            NodeList nodes = d.getDocumentElement().getElementsByTagName(element);
            for (int i = 0; i < nodes.getLength(); i++) {
                Element e = (Element) nodes.item(i);
                if (e.getParentNode() == d.getDocumentElement()) out.add(e);
            }
            token = "true".equals(text(d.getDocumentElement(), "IsTruncated"))
                    ? text(d.getDocumentElement(), "NextContinuationToken") : null;
        } while (token != null && !token.isEmpty());
        return out;
    }

    @Override
    public boolean delete(String name) throws IOException {
        // S3 answers 204 whether or not the object existed: ask first, so the result says
        Response head = send("HEAD", key(name), Map.of(), null, null, false);
        if (head.status() == 404) return false;
        Response r = send("DELETE", key(name), Map.of(), null, null, false);
        if (r.status() / 100 != 2 && r.status() != 404) throw failure("DELETE " + name, r);
        return r.status() != 404;
    }

    @Override
    public void ping() throws IOException {
        Response r = send("HEAD", null, Map.of(), null, null, false);
        if (r.status() / 100 != 2) throw failure("HEAD bucket " + config.bucket(), r);
    }

    /** Creates the bucket when it does not exist (tests and first start; needs the permission). */
    void createBucketIfMissing() throws IOException {
        Response head = send("HEAD", null, Map.of(), null, null, false);
        if (head.status() / 100 == 2) return;
        byte[] body = config.region().equals("us-east-1") ? null
                : ("<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><LocationConstraint>"
                + config.region() + "</LocationConstraint></CreateBucketConfiguration>").getBytes(StandardCharsets.UTF_8);
        Response r = send("PUT", null, Map.of(), null, body, false);
        if (r.status() / 100 != 2 && r.status() != 409) throw failure("create bucket " + config.bucket(), r);
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static Document parse(byte[] xml) throws IOException {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setExpandEntityReferences(false);
            return f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        } catch (Exception e) { // boundary: any parser failure is a bad answer
            throw new IOException("Unreadable S3 answer", e);
        }
    }

    private static String text(Element parent, String tag) {
        NodeList n = parent.getElementsByTagName(tag);
        return n.getLength() == 0 ? "" : n.item(0).getTextContent();
    }

    static String canonicalQuery(Map<String, String> query) {
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(query).forEach((k, v) -> {
            if (!sb.isEmpty()) sb.append('&');
            sb.append(encode(k, false)).append('=').append(encode(v, false));
        });
        return sb.toString();
    }

    /** RFC 3986 encoding as SigV4 wants it: unreserved characters stay, {@code /} stays in a key path. */
    static String encode(String s, boolean keepSlash) {
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_'
                    || c == '.' || c == '~' || (keepSlash && c == '/')) {
                sb.append(c);
            } else {
                sb.append('%').append(String.format("%02X", b & 0xFF));
            }
        }
        return sb.toString();
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            for (int r; (r = in.read(buf)) > 0; ) md.update(buf, 0, r);
            return hex(md.digest());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }
}
