# How to create a plugin

A plugin is a jar that adds tools, hooks, slash commands, endpoints or a page to jllm. This guide builds one, `notes`,
step by step: short notes per user, with settings, an account on another system, an API and a page. The other extension
points are in [Extending the harness](extending.md).

| Step | You get |
|---|---|
| [1](#1-the-project) | a project that compiles |
| [2](#2-describe-the-plugin) | the id, the description, the settings, the connections, the page |
| [3](#3-the-harness-half-tools-hooks-commands) | tools, hooks and commands |
| [4](#4-the-web-half-endpoints-and-storage) | endpoints and storage |
| [5](#5-settings) | how settings are set, merged, locked and read |
| [6](#6-user-connections) | calls with the user's own account |
| [7](#7-a-page) | a page in the web application |
| [8](#8-install-and-enable) | the plugin running |
| [9](#9-test) | tests |
| [10](#10-when-something-does-not-work) | common errors |

A plugin has one or two halves with the same id. The **harness half** (`HarnessPlugin`) works in the CLI, in the web
application and in an embedding program. The **web half** (`WebPlugin`) adds endpoints and works only in the web
application. Write only the one you need.

A plugin jar runs with the full rights of the application. Install only jars you trust, and keep untrusted users out of
the plugin directory.

## 1. The project

```
notes-plugin/
  pom.xml
  src/main/java/example/notes/Notes.java
  src/main/java/example/notes/NotesPlugin.java
  src/main/java/example/notes/NotesWebPlugin.java
  src/main/resources/META-INF/services/org.kendar.llm.harness.plugin.HarnessPlugin
  src/main/resources/META-INF/services/org.kendar.llm.harness.plugin.WebPlugin
  src/main/resources/webui/index.html, notes.css, notes.js
```

`pom.xml`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <groupId>example</groupId>
    <artifactId>notes-plugin</artifactId>
    <version>1.0.0</version>
    <properties>
        <maven.compiler.release>21</maven.compiler.release>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    </properties>
    <dependencies>
        <dependency>
            <groupId>org.kendar.llm</groupId>
            <artifactId>jllm-commons</artifactId>
            <version>3.1.0-jllm</version>
            <scope>provided</scope>
        </dependency>
    </dependencies>
</project>
```

- The build needs JDK 21 or newer, and the jllm artifacts in your Maven repository (`mvn install` in a checkout).
- `jllm-*` is always `provided`: the host brings it. A copy inside your jar breaks the plugin.
- Your own libraries go inside the jar (`jar-with-dependencies` or shade). Jackson and SLF4J come from the host.

Each file under `META-INF/services` holds one line, the class name: `example.notes.NotesPlugin` in the first,
`example.notes.NotesWebPlugin` in the second. Leave out the file of the half you do not have.

## 2. Describe the plugin

Both halves say the same things about themselves, so they share a class:

```java
package example.notes;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.plugin.SettingField.Type;
import org.kendar.llm.harness.plugin.UiEntry;
import org.kendar.llm.harness.plugin.UserConnection;

import java.util.List;

/** What the two halves of the plugin share: the id, the description and the check of the settings. */
final class Notes {
    static final String ID = "notes";

    static final PluginDescriptor DESCRIPTOR = new PluginDescriptor(
            "Keeps short notes per user.",
            List.of(
                    SettingField.of("maxNotes", Type.INT, "Notes per user").withDefault(20).withRange(1, 1000)
                            .withLevels(Level.GLOBAL, Level.ROLE),
                    SettingField.oneOf("order", "Order", "newest", "oldest").withDefault("newest")
                            .withHelp("Which notes come first").withLevels(Level.GLOBAL, Level.ROLE, Level.USER),
                    SettingField.of("greeting", Type.STRING, "Greeting").withDefault("Your notes").needsRestart()),
            List.of(new UserConnection("tracker", "Issue tracker", UserConnection.Kind.TOKEN, true)),
            new UiEntry("Notes", "📝", "/webui/", "index.html"));

    private Notes() {
    }

    static void validate(JsonNode settings) {
        if (settings.path("greeting").asText().length() > 80) {
            throw new IllegalArgumentException("Greeting: at most 80 characters");
        }
    }
}
```

- `id()` matches `[a-z][a-z0-9-]{1,31}` and is unique. It is the key in the settings and part of every address.
- `describe()` is mandatory. With nothing to set, `PluginDescriptor.of("What it does.")` is enough.
- `validateSettings` checks what the fields cannot say (two values that must agree, for example) and throws
  `IllegalArgumentException` with the message to show. It gets the merged values, defaults included.
- The setup wizard and Admin > Plugins call these methods on a plugin that is **not installed**. Do not open files or
  connections in them, nor in the constructor.

## 3. The harness half: tools, hooks, commands

```java
package example.notes;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.tools.SimpleTool;
import org.kendar.llm.harness.tools.ToolKind;

import java.util.Map;

/** The harness half: a tool and a command. */
public final class NotesPlugin implements HarnessPlugin {

    @Override
    public String id() {
        return Notes.ID;
    }

    @Override
    public PluginDescriptor describe() {
        return Notes.DESCRIPTOR;
    }

    @Override
    public void validateSettings(JsonNode settings) {
        Notes.validate(settings);
    }

    @Override
    public void install(PluginRegistrar r, JsonNode settings) {
        r.tool(new SimpleTool("tracker_check", "Whether the user's issue tracker account is connected.",
                SimpleTool.schema(), "Notes", ToolKind.READ_ONLY,
                (ctx, in) -> check(r.connections().headers(ctx, "tracker"))));
        r.command("/tracker", "Whether your issue tracker account is connected", (chatId, arg, history) ->
                check(r.connections().headers(chatId, "tracker")));
        r.command("/notes-settings", "Show the note settings in force", (chatId, arg, history) ->
                r.pluginSettings().effective(chatId).toString());
    }

    /** Where a real plugin calls the other system with these headers. Never return them: the model would read the token. */
    private static String check(Map<String, String> headers) {
        return headers.containsKey("Authorization") ? "The tracker is connected" : "No credentials";
    }
}
```

- `install` runs once, when the application starts.
- The model reads the description of a tool to decide when to call it; say what it returns. `ToolKind` drives the
  approval: `READ_ONLY` runs without a question, `FILE_EDIT` and `OTHER` may ask. More in [tools](extending.md#1-tools).
- `r.hook(HookEvent.POST_TOOL, ctx -> { ...; return HookResult.allow(); })` follows or stops what the agent does; see
  [hooks](extending.md#2-hooks).
- A command starts with `/` and has no spaces. It runs without the model, and the user sees the text it returns.
- `r.services()` finds what the host and other plugins publish, such as `AgentRuns` to run a task with the model
  ([plugins and slash commands](extending.md#3-plugins-and-slash-commands)).

## 4. The web half: endpoints and storage

```java
package example.notes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.WebContext;
import org.kendar.llm.harness.plugin.WebPlugin;
import org.kendar.llm.harness.plugin.WebResponse;

import java.util.Collections;
import java.util.List;

/** The web half: the endpoints under /api/plugins/notes/ that the page calls. */
public final class NotesWebPlugin implements WebPlugin {

    @Override
    public String id() {
        return Notes.ID;
    }

    @Override
    public PluginDescriptor describe() {
        return Notes.DESCRIPTOR;
    }

    @Override
    public void validateSettings(JsonNode settings) {
        Notes.validate(settings);
    }

    @Override
    public void install(WebContext c) {
        String greeting = c.settings().path("greeting").asText("Your notes"); // needs a restart: read once
        c.route("GET", "/notes", r -> {
            JsonNode s = c.pluginSettings().effective(r); // the values of this user, now
            List<String> ids = new java.util.ArrayList<>(c.storage().ids(r.user(), "notes"));
            if (s.path("order").asText().equals("newest")) Collections.reverse(ids);
            ArrayNode notes = JsonNodeFactory.instance.arrayNode();
            ids.forEach(id -> c.storage().get(r.user(), "notes", id).ifPresent(notes::add));
            var out = JsonNodeFactory.instance.objectNode().put("greeting", greeting);
            out.set("notes", notes);
            return WebResponse.ok(out);
        });
        c.route("POST", "/notes", r -> {
            int max = c.pluginSettings().effective(r).path("maxNotes").asInt();
            if (c.storage().ids(r.user(), "notes").size() >= max) {
                return WebResponse.error(409, "At most " + max + " notes");
            }
            String text = r.body() == null ? "" : r.body().path("text").asText();
            if (text.isBlank()) return WebResponse.error(400, "Write something first");
            JsonNode note = JsonNodeFactory.instance.objectNode().put("text", text);
            c.storage().put(r.user(), "notes", String.format("%015d", System.currentTimeMillis()), note);
            c.events().push(r.user(), "added", note);
            return WebResponse.ok(note);
        });
    }
}
```

- An endpoint is mounted under `/api/plugins/<id>`: the first one here is `GET /api/plugins/notes/notes`. A pattern may
  have parameters: `/notes/{id}`, read with `r.param("id")`.
- The caller is already signed in. Take the user from `r.user()`, `r.roles()` and `r.admin()`, never from the body, and
  check yourself what an administrator only may do.
- Requests and answers are JSON. An exception in a handler is a 500; return `WebResponse.error(status, message)` for
  what the user can fix.
- `c.storage()` keeps JSON documents by user and collection, in files or in the database, as the host is configured.
  `PluginStorage.GLOBAL` is the shared area. The user's documents are in the data export and go when the user is deleted.
- `c.events().push(user, type, data)` reaches the pages the user has open, on every node of a cluster.
- `requires()` lists the ids of web plugins that must load first. `close()` runs when the application stops.

## 5. Settings

You declare the fields; the host draws the form, checks the values and stores them. The same declaration serves the web
application and the [setup wizard](../getting-started/setup-wizard.md).

| Type | Value |
|---|---|
| `STRING`, `BOOL` | text, true or false |
| `INT`, `NUMBER` | a number; limit it with `withRange(min, max)` |
| `ENUM` | one of the options: `SettingField.oneOf(key, label, "a", "b")` |
| `SIZE` | bytes, or text such as `256MB` |
| `STRING_LIST`, `STRING_MAP` | a list of texts, an object of texts |
| `SECRET_REF` | `env:NAME`, an environment variable of the server. The secret itself is refused |

### Levels

`withLevels(...)` says who can set a field. Without it, only `GLOBAL`.

| Level | Set by | Where |
|---|---|---|
| `GLOBAL` | an administrator, for everybody | Admin > Plugins, the wizard, the settings file |
| `ROLE` | an administrator, for the users of a role | Admin > Roles > the role > Plugins |
| `USER` | each user, for themselves | Settings > Plugins |

The most specific value wins: user, role, global, default. With several roles, the first in the order set in
Admin > Plugins wins.

**Never give `USER` to a limit or a permission**: users could raise it for themselves. A user is free to change a `USER`
field within its type, options and range. The administrator can lock such a field for the whole installation, with
*Users can change this* in Admin > Plugins: users' values are then refused, and the ones already stored are not used
until the field is unlocked.

### Read them at each call

```java
JsonNode s = r.pluginSettings().effective(ctx);      // a tool: the user of the chat
JsonNode s = r.pluginSettings().effective(chatId);   // a command or a hook
JsonNode s = c.pluginSettings().effective(request);  // an endpoint
```

The defaults are already in. A change applies from the next call, on every node, without a restart.

**A setting should not need a restart.** Do not copy a value into a field in `install`. Keep `pluginSettings()` and ask it
where the value is used. Outside a call (a timer, a background thread) there is no user: `effective((String) null)`
gives the global values.

```java
Supplier<JsonNode> now = () -> r.pluginSettings().effective((String) null);
```

- A timer reads its period again before each wait, so a shorter one does not wait for the end of the longer one.
- Work in progress ends with the values it started with; the next one takes the new values.
- Still check the values in `install`, so that a bad settings file is refused at the start.

A value that builds something shared by every call, and that cannot be replaced while calls use it (an open store, a
script engine), is the exception: declare it with `needsRestart()`; the form then says so. Such a field is always `GLOBAL`, and `effective` keeps returning the value of the last start. A field
without `needsRestart()` that you read only once is a bug: the administrator changes it and nothing happens.

**On several nodes** the plugin has nothing to do, as long as it asks at each use: with `jllm.cluster=redis` a change is
signalled and every node reads the stored settings again; without the signal a node sees it at its next poll
(`jllm.maintenance.poll-seconds`). Consequences:

- For a moment two nodes can use different values. Do not build a lock or a unique choice on a setting.
- A value cached in a field, or passed on to other nodes by the plugin itself, is wrong on the others: cache nothing.
- A path names a directory of each node: it must exist, or be shared, on all of them.
- A `needsRestart()` field needs a restart of every node; they can be restarted one at a time, and until the last one the
  nodes run with different values.

The cluster itself (`jllm.cluster` and its Redis address) is not a plugin setting: it is read once, when a node starts.

`install(registrar, settings)` and `WebContext.settings()` hold the global values as configured, **without** the defaults.

A `SECRET_REF` value is the reference. Resolve it where you use it: `System.getenv(ref.substring("env:".length()))`. In
the web application the name must be one that `jllm.admin.provider-env-allow` allows.

## 6. User connections

When the plugin calls another system as the user, declare a connection. The host does the login, keeps the token
encrypted and refreshes it.

```java
new UserConnection("tracker", "Issue tracker", UserConnection.Kind.TOKEN, true)
```

| | |
|---|---|
| `TOKEN` | the user pastes a token in Settings > Connections. It is sent as `Authorization: Bearer ...` |
| `OAUTH` | the user logs in with the browser. The host adds the fields of the client to Admin > Plugins: `<name>ClientId`, `<name>ClientSecret` (`env:NAME`), `<name>Issuer` or `<name>AuthorizationUrl` and `<name>TokenUrl`, `<name>DeviceUrl`, `<name>Scopes`, `<name>Flow`. To give one a default, declare a field with that key |
| last argument `true` | every user has their own account |
| last argument `false` | one account for everybody, connected by an administrator |

```java
Map<String, String> headers = r.connections().headers(ctx, "tracker");
```

- The user is the one of the chat or of the request. Never let a tool take a user name for this: the model would choose
  whose account to use.
- A user who is not connected gets a `LoginRequiredException`. Do not catch it: the host asks them to connect.
- After a 401 from the other system call `connections().unauthorized(ctx, "tracker")`, then ask for the headers once more.
- Never return, log or store the headers.

In the web application, per-user connections need the environment variable `JLLM_TOKEN_KEY`, and a browser login also
needs `jllm.web.public-url`. Without them the plugin cannot be enabled, and the message says which one is missing.

## 7. A page

`new UiEntry(label, icon, folder, file)` adds an entry to the navigation of the web application. The files are static and
inside the jar; if you use a build tool, ship its output. They are served **without sign-in** at `/plugins/<id>/ui/`, so
they must not contain secrets. Folder and file names use letters, digits, `.`, `_` and `-`.

`webui/index.html`:

```html
<!doctype html>
<html lang="en">
<meta charset="utf-8">
<title>Notes</title>
<link rel="stylesheet" href="notes.css">
<h1 id="greeting"></h1>
<form id="add"><input id="text" aria-label="New note"><button>Add</button></form>
<p id="error" role="alert"></p>
<ul id="notes"></ul>
<script type="module" src="notes.js"></script>
```

`webui/notes.css`:

```css
body { font: 15px sans-serif; margin: 1.5rem; }
body[data-theme=dark] { background: #1b1d21; color: #e8e8e8; }
```

The page runs in a sandboxed frame. It has no cookie, no `localStorage` and no access to the web application, and `fetch`
is blocked. It asks the web application to call its API. `webui/notes.js`:

```js
// The page has no session: the web application makes the calls for it.
const waiting = new Map();
let next = 1;

function call(method, path, body) {
  return new Promise((resolve, reject) => {
    const id = next++;
    waiting.set(id, {resolve, reject});
    parent.postMessage({type: 'jllm:request', id, method, path, body}, '*');
  });
}

addEventListener('message', e => {
  if (e.source !== parent) return;
  const m = e.data;
  if (m.type === 'jllm:response') {
    const w = waiting.get(m.id);
    waiting.delete(m.id);
    if (m.status >= 200 && m.status < 300) w.resolve(m.body);
    else w.reject(new Error(m.body?.error || 'Error ' + m.status));
  } else if (m.type === 'jllm:theme') document.body.dataset.theme = m.theme;
  else if (m.type === 'jllm:event' && m.event === 'added') load();
});

const $ = id => document.getElementById(id);

async function load() {
  const r = await call('GET', '/notes');
  $('greeting').textContent = r.greeting;
  $('notes').replaceChildren(...r.notes.map(n => {
    const li = document.createElement('li');
    li.textContent = n.text; // never innerHTML: the text comes from a user
    return li;
  }));
}

$('add').addEventListener('submit', async e => {
  e.preventDefault();
  $('error').textContent = '';
  try {
    await call('POST', '/notes', {text: $('text').value});
    $('text').value = '';
  } catch (err) { $('error').textContent = err.message; }
});

load();
```

| Message | Direction | Content |
|---|---|---|
| `jllm:request` | page to host | `id`, `method` (GET, POST, PUT, DELETE), `path` relative to `/api/plugins/<id>`, `body` |
| `jllm:response` | host to page | `id`, `status`, `body`. Status 0: the server did not answer |
| `jllm:event` | host to page | `event` (the type), `data`: what `events().push` sent |
| `jllm:theme` | host to page | `theme`: `dark` or `light` |

- Scripts, styles, images and fonts load only from the plugin's own folder: no CDN, no inline script.
- Keep to one HTML document and switch views in it. When the frame loads another document, the host closes the bridge.
- Handle forms in JavaScript with `preventDefault()`; a form that submits by itself is blocked.

## 8. Install and enable

1. `mvn package`, then copy the jar into the plugin directory: `--jllm.plugin-dir=<dir>` for the web application
   (default `./plugins`), `--plugin-dir <dir>` for the CLI. Keep one version of each jar there.
2. Restart. A jar that is found but not enabled is not loaded.
3. Enable it: Admin > Plugins, the setup wizard, or the settings file:

   ```json
   "plugins": {
     "notes": { "enabled": true, "settings": { "maxNotes": 50 } }
   }
   ```
4. Restart: a plugin is loaded only at the start.

A loaded plugin can be switched off in Admin > Plugins without a restart, on every node: its tools, commands, endpoints,
page and document readers refuse, its hooks do nothing (except `AUDIT`), and all work again when it is back on. The tools
stay in the list the model sees, so a chat keeps its prompt cache. Work in progress goes on. What the plugin does by itself (a
timer, a service other plugins call) is its own job: ask `PluginSwitch.isOn(services, ID)` there. A built-in tool it
replaced comes back only after a restart. The plugins the application passes itself (audit, limits) are switched by a
restart only.

What an administrator saves in Admin > Plugins wins over the settings file and the `jllm.plugins.*` properties, one key
at a time. *Reset* gives the value of the file back.

## 9. Test

The declaration needs no server:

```java
@Test
void theDefaultsAreValid() {
    NotesPlugin plugin = new NotesPlugin();
    JsonNode defaults = PluginMerge.merge(plugin.describe(), null, List.of());
    assertDoesNotThrow(() -> plugin.validateSettings(defaults));
    assertEquals(20, defaults.get("maxNotes").asInt());
}
```

The web half runs on a `WebPluginHost`, without HTTP:

```java
@Test
void aUserSeesTheirOwnNotesOnly() throws Exception {
    ObjectMapper json = new ObjectMapper();
    PluginStorage storage = new MemoryPluginStorage();
    WebPluginHost host = new WebPluginHost(new ServiceRegistry(), id -> storage,
            json.readTree("{\"notes\":{\"enabled\":true}}"));
    host.load(List.of(new NotesWebPlugin()));
    host.dispatch("notes", new WebRequest("POST", "/notes", Map.of(), Map.of(),
            json.readTree("{\"text\":\"hello\"}"), "ann", false, Set.of()));
    WebResponse bob = host.dispatch("notes", new WebRequest("GET", "/notes", Map.of(), Map.of(), null, "bob", false, Set.of()));
    assertEquals(0, bob.body().get("notes").size());
}
```

A plugin of this repository also tests its settings in the form of the web UI, without a browser. Add `jllm-test-ui` (not
published) with scope `test`:

```java
@Test
void anAdministratorChangesTheSettings() {
    try (UiPluginForm form = UiPluginForm.global(new NotesPlugin())) { // role(...): the form of a role
        form.showsEveryField();
        form.change("maxNotes", 50);
        form.refuses("maxNotes", 0, "must be at least 1");
        form.reset("maxNotes");
    }
}
```

`change` types the value, saves, and checks the request and the answer; the server side is the real settings API, which calls
`validateSettings`. The plugin is never installed.

`PluginMerge`, `MemoryPluginStorage`, `ServiceRegistry` and `WebPluginHost` are in `org.kendar.llm.harness.plugin`; add
`jllm-harness` and JUnit with scope `test`. To test tools with a scripted model see [testing](extending.md#12-testing).

## 10. When something does not work

| What you see | Why |
|---|---|
| `plugin 'x' found ... but not listed under plugins; not loaded` | enable it (step 8) |
| `plugin 'x' is listed under plugins but was not found` | the jar is not in the plugin directory, or `META-INF/services` is missing or names another class |
| `Two plugins have the id 'x'` | two versions of the jar are in the directory; remove one, or list it in `.jarignore` |
| `... was built for another version of jllm: it has no describe()` | build the plugin again with the version you run |
| `has an invalid description: ...` | a field or a connection is declared wrongly; the message names it |
| `connection 'x' of plugin 'y' is not configured` | an administrator must set its issuer or token URL, then restart |
| A setting changes nothing | it is read only in `install` and not declared with `needsRestart()` |
| A page is blank | look at the browser console: usually an inline script, a file from another server, or `fetch` |
| `ClassCastException` between equal class names | a `jllm-*` jar is packed inside the plugin |

The start log has one line that sums up what loaded: `plugins loaded: [...], disabled: [...], not listed: [...]`.
