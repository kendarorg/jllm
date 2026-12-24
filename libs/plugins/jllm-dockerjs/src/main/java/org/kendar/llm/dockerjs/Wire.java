package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** JSON helpers and text caps of the protocol. */
final class Wire {

    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private Wire() {
    }

    /** {@code n} random bytes as base64url without padding. */
    static String random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static ObjectNode message(String type, String run, String token) {
        ObjectNode m = MAPPER.createObjectNode();
        m.put("v", Tuning.VERSION);
        m.put("type", type);
        m.put("run", run);
        m.put("token", token);
        return m;
    }

    static String line(ObjectNode m) {
        try {
            return MAPPER.writeValueAsString(m);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean sameSecret(String a, String b) {
        return a != null && b != null
                && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** At most {@code max} UTF-8 bytes of {@code s}, cut on a character boundary. */
    static String cap(String s, int max) {
        if (s == null) return null;
        if (s.length() * 3L <= max) return s;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length <= max) return s;
        String cut = new String(b, 0, max, StandardCharsets.UTF_8);
        int i = cut.length();
        while (i > 0 && cut.charAt(i - 1) == '�') i--;
        return cut.substring(0, i);
    }

    /** Output of a runner is untrusted text: control characters other than line breaks and tabs are dropped. */
    static String sanitize(String s) {
        if (s == null) return null;
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean bad = c < 0x20 && c != '\n' && c != '\t' && c != '\r' || c == 0x7f || c >= 0x80 && c < 0xa0;
            if (bad && sb == null) sb = new StringBuilder(s.length()).append(s, 0, i);
            if (!bad && sb != null) sb.append(c);
        }
        return sb == null ? s : sb.toString();
    }

    static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }
}
