package org.kendar.llm.web.backup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.auth.OAuthToken;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.SubAgentRunData;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** The optional sections: secrets (encrypted), chats, their sub-agent runs and state documents, and files (workspaces, uploads, the newest container workspace snapshots). */
final class DataSections {

    private static final JsonNodeFactory F = JsonNodeFactory.instance;
    /** Chat ids are generated ids; anything else in an archive is refused (it becomes a directory name). */
    private static final Pattern CHAT_ID = Pattern.compile("[A-Za-z0-9_-]{1,80}");
    /** Internal harness data of a chat dir: the history is part of the chats section, not of the files. */
    private static final Pattern OWNER = Pattern.compile("(chat|user)/[A-Za-z0-9_-]{1,80}");
    private static final String HIDDEN_DIR = ".jllm";

    private DataSections() {
    }

    // =========================================================================================== secrets

    /** Per-user and shared tokens (LiteLLM keys, OAuth), encrypted under the passphrase of the backup. */
    static final class SecretsSection extends Section {
        private final Stores s;
        private final char[] writePassphrase;

        /** @param writePassphrase the passphrase to encrypt with at backup time; null on the restore side */
        SecretsSection(Stores s, char[] writePassphrase) {
            this.s = s;
            this.writePassphrase = writePassphrase;
        }

        @Override
        String name() {
            return "secrets";
        }

        private List<String> principals() {
            List<String> out = new ArrayList<>();
            out.add(null); // the sources shared by every user
            s.users().all().stream().map(User::id).sorted().forEach(out::add);
            return out;
        }

        private ArrayNode model() {
            ArrayNode a = F.arrayNode();
            for (String p : principals()) {
                for (String name : s.tokens().names(p)) {
                    s.tokens().get(p, name).ifPresent(t -> {
                        ObjectNode n = F.objectNode();
                        if (p != null) n.put("principal", p);
                        n.put("name", name).put("access", t.access());
                        if (t.refresh() != null) n.put("refresh", t.refresh());
                        n.put("expiresAt", t.expiresAt());
                        n.set("extra", Archive.MAPPER.valueToTree(new TreeMap<>(t.extra())));
                        a.add(n);
                    });
                }
            }
            return a;
        }

        private static String key(JsonNode n) {
            return F.arrayNode().add(n.path("principal").asText("")).add(n.get("name").asText()).toString();
        }

        /** The fingerprint is a digest, so the dry run never shows a token. */
        private static Map<String, String> items(JsonNode a) {
            Map<String, String> out = new LinkedHashMap<>();
            for (JsonNode n : a) {
                out.put(key(n), java.util.HexFormat.of().formatHex(Archive.sha().digest(canon(n).getBytes(StandardCharsets.UTF_8))));
            }
            return out;
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            if (writePassphrase == null || writePassphrase.length == 0) throw new IOException("includeSecrets needs a passphrase");
            ArrayNode a = model();
            w.bytes("secrets.enc", SecretsCrypto.encrypt(Archive.MAPPER.writeValueAsBytes(a), writePassphrase));
            return a.size();
        }

        @Override
        Map<String, String> current() {
            return items(model());
        }

        /** @throws SecretsCrypto.WrongPassphraseException when the passphrase does not open the secrets */
        ArrayNode open(Archive.Reader r, char[] passphrase) throws IOException {
            if (passphrase == null || passphrase.length == 0) throw new IOException("The archive has secrets: a passphrase is needed");
            JsonNode a = Archive.MAPPER.readTree(SecretsCrypto.decrypt(r.bytes("secrets.enc"), passphrase));
            if (!a.isArray()) throw new IOException("secrets.enc is not valid");
            return (ArrayNode) a;
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            return items(open(r, ctx.passphrase()));
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            ArrayNode a = open(r, ctx.passphrase()); // a wrong passphrase stops here, before any write of this section
            Set<String> keep = new LinkedHashSet<>();
            for (JsonNode n : a) {
                String principal = n.hasNonNull("principal") ? n.get("principal").asText() : null;
                if (principal != null && !s.users().exists(principal)) continue;
                Map<String, String> extra = new LinkedHashMap<>();
                n.path("extra").fields().forEachRemaining(e -> extra.put(e.getKey(), e.getValue().asText()));
                s.tokens().put(principal, n.get("name").asText(), new OAuthToken(n.get("access").asText(),
                        n.hasNonNull("refresh") ? n.get("refresh").asText() : null, n.path("expiresAt").asLong(0), extra));
                keep.add(key(n));
            }
            if (ctx.mode() != Mode.REPLACE) return;
            for (JsonNode n : model()) {
                if (!keep.contains(key(n))) {
                    s.tokens().remove(n.hasNonNull("principal") ? n.get("principal").asText() : null, n.get("name").asText());
                }
            }
        }
    }

    // =========================================================================================== chats

    static final class ChatsSection extends Section {
        private final Stores s;

        ChatsSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "chats";
        }

        private List<ChatSessionData> all() {
            return s.harness().sessions().list().stream().sorted(java.util.Comparator.comparing(ChatSessionData::chatId)).toList();
        }

        /** The chat row without the log and without its version (the store's save counter, not content). */
        private static JsonNode row(ChatSessionData c) {
            com.fasterxml.jackson.databind.node.ObjectNode n = Archive.MAPPER.valueToTree(c.withoutMessages());
            n.remove("version");
            return n;
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            int n = 0;
            for (ChatSessionData c : all()) {
                if (!CHAT_ID.matcher(c.chatId()).matches()) continue;
                ChatSessionData full = s.harness().sessions().find(c.chatId()).orElse(c); // the list may not carry the log
                w.json("chats/" + c.chatId() + "/chat.json", row(full));
                String log = full.messagesJson() == null ? "" : full.messagesJson();
                w.bytes("chats/" + c.chatId() + "/messages.jsonl", log.getBytes(StandardCharsets.UTF_8));
                n++;
            }
            return n;
        }

        @Override
        Map<String, String> current() {
            Map<String, String> out = new LinkedHashMap<>();
            for (ChatSessionData c : all()) out.put(c.chatId(), canon(row(c)) + "#" + c.messageCount());
            return out;
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            Map<String, String> out = new LinkedHashMap<>();
            for (String n : r.names("chats/")) {
                String[] p = n.split("/");
                if (p.length != 3 || !CHAT_ID.matcher(p[1]).matches() || !(p[2].equals("chat.json") || p[2].equals("messages.jsonl"))) {
                    throw new IOException("Unexpected chat entry " + n);
                }
                if (p[2].equals("chat.json")) {
                    if (!r.has("chats/" + p[1] + "/messages.jsonl")) throw new IOException("Chat " + p[1] + " has no messages.jsonl");
                    JsonNode row = r.json(n);
                    out.put(p[1], canon(row) + "#" + row.path("messageCount").asInt());
                }
            }
            return out;
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            Set<String> keep = new LinkedHashSet<>();
            for (String id : incoming(r, ctx).keySet()) {
                ChatSessionData row = Archive.MAPPER.treeToValue(r.json("chats/" + id + "/chat.json"), ChatSessionData.class);
                String log = new String(r.bytes("chats/" + id + "/messages.jsonl"), StandardCharsets.UTF_8);
                s.harness().sessions().restore(row.withLoadedMessages(log));
                keep.add(id);
            }
            if (ctx.mode() != Mode.REPLACE) return;
            for (ChatSessionData c : all()) {
                if (keep.contains(c.chatId())) continue;
                s.harness().sandbox().deleteWorkDir(c.chatId());
                s.harness().deleteChat(c.chatId());
            }
        }
    }

    // =========================================================================================== chat state

    /**
     * {@code chat-state/<chatId>/runs.json} (the sub-agent run log of the chat) and
     * {@code chat-state/<chatId>/state/<name>.json} (its state documents: tool grants, todo lists). Taken with the
     * chats (same option) and restored onto the chats that exist. The mnemonic decisions are not here: they are derived
     * from the message log and start over from it when missing.
     */
    static final class ChatStateSection extends Section {
        private static final Pattern DOC_NAME = Pattern.compile("[A-Za-z0-9._-]{1,120}");
        private final Stores s;

        ChatStateSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "chat-state";
        }

        private List<String> chatIds() {
            return s.harness().sessions().list().stream().map(ChatSessionData::chatId).filter(i -> CHAT_ID.matcher(i).matches())
                    .sorted().toList();
        }

        private static JsonNode runs(List<SubAgentRunData> list) {
            return Archive.MAPPER.valueToTree(list);
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            int n = 0;
            for (String id : chatIds()) {
                var list = s.harness().subAgentRuns().list(id);
                if (!list.isEmpty()) {
                    w.json("chat-state/" + id + "/runs.json", runs(list));
                    n += list.size();
                }
                for (String name : s.harness().stateStore().names(id)) {
                    JsonNode doc = s.harness().stateStore().load(id, name);
                    if (doc == null || !DOC_NAME.matcher(name).matches()) continue;
                    w.json("chat-state/" + id + "/state/" + name + ".json", doc);
                    n++;
                }
            }
            return n;
        }

        @Override
        Map<String, String> current() {
            Map<String, String> out = new LinkedHashMap<>();
            for (String id : chatIds()) {
                for (SubAgentRunData r : s.harness().subAgentRuns().list(id)) out.put(id + "/run/" + r.id(), canon(Archive.MAPPER.valueToTree(r)));
                for (String name : s.harness().stateStore().names(id)) {
                    JsonNode doc = s.harness().stateStore().load(id, name);
                    if (doc != null) out.put(id + "/state/" + name, canon(doc));
                }
            }
            return out;
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            Map<String, String> out = new LinkedHashMap<>();
            for (String n : r.names("chat-state/")) {
                String[] p = n.split("/");
                if (p.length == 3 && p[2].equals("runs.json") && CHAT_ID.matcher(p[1]).matches()) {
                    for (JsonNode run : r.json(n)) out.put(p[1] + "/run/" + run.path("id").asText(), canon(run));
                } else if (p.length == 4 && p[2].equals("state") && p[3].endsWith(".json") && CHAT_ID.matcher(p[1]).matches()
                        && DOC_NAME.matcher(p[3].substring(0, p[3].length() - ".json".length())).matches()) {
                    out.put(p[1] + "/state/" + p[3].substring(0, p[3].length() - ".json".length()), canon(r.json(n)));
                } else {
                    throw new IOException("Unexpected chat state entry " + n);
                }
            }
            return out;
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            Set<String> chats = new LinkedHashSet<>(chatIds());
            Set<String> touched = new LinkedHashSet<>();
            for (String n : r.names("chat-state/")) {
                String id = n.split("/")[1];
                if (!chats.contains(id)) continue; // the chats of the archive were skipped: nothing to attach to
                if (ctx.mode() == Mode.REPLACE && touched.add(id)) {
                    s.harness().subAgentRuns().deleteChat(id);
                    s.harness().stateStore().delete(id);
                }
                if (n.endsWith("/runs.json")) {
                    for (JsonNode run : r.json(n)) s.harness().subAgentRuns().record(Archive.MAPPER.treeToValue(run, SubAgentRunData.class));
                } else {
                    String name = n.substring(n.lastIndexOf('/') + 1, n.length() - ".json".length());
                    s.harness().stateStore().save(id, name, r.json(n));
                }
            }
            if (ctx.mode() != Mode.REPLACE) return;
            for (String id : chats) { // chats the archive holds no state for: none either
                if (touched.contains(id)) continue;
                s.harness().subAgentRuns().deleteChat(id);
                s.harness().stateStore().delete(id);
            }
        }
    }

    // =========================================================================================== files

    /**
     * {@code files/chats/<chatId>/<path>}: the workspace and uploaded files of every chat (streamed, no symbolic
     * link, never the {@code .jllm} folder), and {@code files/sandbox/}: the newest workspace snapshots of the container
     * runner, made by its own backup ({@code index.json} names the owner of each).
     */
    static final class FilesSection extends Section {
        private final Stores s;

        FilesSection(Stores s) {
            this.s = s;
        }

        @Override
        String name() {
            return "files";
        }

        private Path root(String chatId) {
            return s.harness().sandbox().chatStorage(chatId).toAbsolutePath().normalize();
        }

        /** Relative path (slashes) to file, for the regular files of a chat's workspace. */
        private Map<String, Path> workspace(String chatId) throws IOException {
            Path root = root(chatId);
            Map<String, Path> out = new TreeMap<>();
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return out;
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    boolean skip = a.isOther() || Files.isSymbolicLink(d)
                            || (d.getParent() != null && d.getParent().equals(root) && d.getFileName().toString().equals(HIDDEN_DIR));
                    return skip ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    if (a.isRegularFile() && !Files.isSymbolicLink(f)) out.put(root.relativize(f).toString().replace('\\', '/'), f);
                    return FileVisitResult.CONTINUE;
                }
            });
            return out;
        }

        @Override
        int write(Archive.Writer w) throws IOException {
            int n = 0;
            Set<String> owners = new LinkedHashSet<>();
            for (ChatSessionData c : s.harness().sessions().list()) {
                if (!CHAT_ID.matcher(c.chatId()).matches()) continue;
                for (var e : workspace(c.chatId()).entrySet()) {
                    try {
                        Archive.checkName("files/chats/" + c.chatId() + "/" + e.getKey());
                    } catch (IllegalArgumentException ex) {
                        continue; // a name the archive cannot carry safely
                    }
                    w.file("files/chats/" + c.chatId() + "/" + e.getKey(), e.getValue());
                    n++;
                }
                String owner = s.sandbox().backupOwnerOf(c.chatId());
                if (owner != null && owners.add(owner)) {
                    try {
                        s.sandbox().backupNow(c.chatId()); // the backup of a running container: a snapshot
                    } catch (RuntimeException ex) { // boundary: a chat with no container has nothing to back up
                        org.slf4j.LoggerFactory.getLogger(BackupService.class).debug("No sandbox backup for {}: {}", c.chatId(), ex.toString());
                    }
                }
            }
            ArrayNode index = F.arrayNode();
            for (String owner : s.sandbox().backupOwners()) {
                var info = s.sandbox().backupInfo(owner);
                if (info.isEmpty()) continue;
                String entry = "files/sandbox/" + owner.replace('/', '_') + ".zip";
                try (InputStream in = s.sandbox().openBackup(owner)) {
                    w.stream(entry, in);
                }
                index.add(F.objectNode().put("owner", owner).put("entry", entry).put("userId", info.get().userId()));
                n++;
            }
            if (!index.isEmpty()) w.json("files/sandbox.json", index);
            return n;
        }

        @Override
        Map<String, String> current() throws IOException {
            Map<String, String> out = new LinkedHashMap<>();
            for (ChatSessionData c : s.harness().sessions().list()) {
                if (!CHAT_ID.matcher(c.chatId()).matches()) continue;
                for (var e : workspace(c.chatId()).entrySet()) out.put("chat/" + c.chatId() + "/" + e.getKey(), String.valueOf(Files.size(e.getValue())));
            }
            for (String owner : s.sandbox().backupOwners()) {
                s.sandbox().backupInfo(owner).ifPresent(i -> out.put("sandbox/" + owner, String.valueOf(i.size())));
            }
            return out;
        }

        @Override
        Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException {
            Map<String, String> out = new LinkedHashMap<>();
            for (String n : r.names("files/chats/")) {
                String[] p = n.split("/", 4);
                if (p.length != 4 || !CHAT_ID.matcher(p[2]).matches()) throw new IOException("Unexpected file entry " + n);
                out.put("chat/" + p[2] + "/" + p[3], String.valueOf(r.size(n)));
            }
            if (r.has("files/sandbox.json")) {
                for (JsonNode e : r.json("files/sandbox.json")) {
                    String entry = e.path("entry").asText();
                    if (!OWNER.matcher(e.path("owner").asText()).matches() || !entry.startsWith("files/sandbox/")) {
                        throw new IOException("files/sandbox.json: invalid owner or entry");
                    }
                    if (!r.has(entry)) throw new IOException("files/sandbox.json names a missing entry " + entry);
                    out.put("sandbox/" + e.path("owner").asText(), String.valueOf(workspaceBytes(r, entry)));
                }
            }
            return out;
        }

        /**
         * The bytes of the files in a workspace zip of the archive: the measure of {@code Snapshot.size}, which
         * {@link #current()} gives for the snapshot in the store (the zip's own size is compressed and never equal).
         */
        private static long workspaceBytes(Archive.Reader r, String entry) throws IOException {
            long total = 0;
            try (ZipInputStream in = new ZipInputStream(r.open(entry))) {
                for (ZipEntry z; (z = in.getNextEntry()) != null; ) {
                    if (!z.isDirectory()) total += in.transferTo(java.io.OutputStream.nullOutputStream());
                }
            }
            return total;
        }

        @Override
        void apply(Archive.Reader r, Ctx ctx) throws IOException {
            Map<String, Set<String>> byChat = new LinkedHashMap<>();
            for (String n : r.names("files/chats/")) {
                String[] p = n.split("/", 4);
                if (p.length != 4 || !CHAT_ID.matcher(p[2]).matches()) throw new IOException("Unexpected file entry " + n);
                if (s.harness().sessions().find(p[2]).isEmpty()) continue; // no chat to attach the files to
                byChat.computeIfAbsent(p[2], k -> new LinkedHashSet<>()).add(p[3]);
                Path root = root(p[2]);
                Path target = root.resolve(p[3]).normalize();
                if (!target.startsWith(root) || target.startsWith(root.resolve(HIDDEN_DIR))) throw new IOException("Unsafe file entry " + n);
                Files.createDirectories(target.getParent());
                for (Path d = target.getParent(); !d.equals(root); d = d.getParent()) {
                    if (Files.isSymbolicLink(d)) throw new IOException("Unsafe file entry " + n + ": a link in its path");
                }
                if (Files.isSymbolicLink(target)) Files.delete(target);
                Path tmp = Files.createTempFile(target.getParent(), ".restore", ".tmp");
                try (InputStream in = r.open(n)) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
            if (ctx.mode() == Mode.REPLACE) { // in the chats of the archive, what it does not hold goes
                for (var e : byChat.entrySet()) {
                    for (String rel : workspace(e.getKey()).keySet()) {
                        if (!e.getValue().contains(rel)) Files.deleteIfExists(root(e.getKey()).resolve(rel));
                    }
                }
            }
            if (r.has("files/sandbox.json")) {
                for (JsonNode e : r.json("files/sandbox.json")) {
                    try (InputStream in = r.open(e.path("entry").asText())) {
                        s.sandbox().importBackup(e.path("owner").asText(), e.hasNonNull("userId") ? e.get("userId").asText() : null, in);
                    }
                }
            }
        }
    }
}
