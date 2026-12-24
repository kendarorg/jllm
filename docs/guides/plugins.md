# How to create a plugin

A plugin is a jar that adds tools, hooks, slash commands, endpoints or screens to jllm. This guide builds one, `notes`,
step by step: short notes per user, with settings, an account on another system, an API and a screen. The other extension
points are in [Extending the harness](extending.md).

| Step | You get |
|---|---|
| [1](#1-the-project) | a project that compiles |
| [2](#2-describe-the-plugin) | the id, the description, the settings, the connections, the menu |
| [3](#3-the-harness-half-tools-hooks-commands) | tools, hooks and commands |
| [4](#4-the-web-half-endpoints-and-storage) | endpoints and storage |
| [5](#5-settings) | how settings are set, merged, locked and read |
| [6](#6-user-connections) | calls with the user's own account |
| [7](#7-a-screen-in-the-main-menu) | a screen in the web application |
| [8](#8-install-and-enable) | the plugin running |
| [9](#9-test) | tests |
| [10](#10-when-something-does-not-work) | common errors |

A plugin has one or two halves with the same id. The **harness half** (`HarnessPlugin`) works in the CLI, in the web
application and in an embedding program. The **web half** (`WebPlugin`) adds endpoints and works only in the web
application. Write only the one you need.

**Installing a plugin means trusting it completely.** Its jar runs with the full rights of the server, and its screens run in
the page of the web application with the session of the signed-in user: what an administrator can do, a script of the
plugin can do while an administrator is signed in. Nothing isolates either of them. Install only jars you trust, and keep
untrusted users out of the plugin directory.

## 1. The project

```
notes-plugin/
  pom.xml
  src/main/java/example/notes/Notes.java
  src/main/java/example/notes/NotesPlugin.java
  src/main/java/example/notes/NotesWebPlugin.java
  src/main/resources/META-INF/services/org.kendar.llm.harness.plugin.HarnessPlugin
  src/main/resources/META-INF/services/org.kendar.llm.harness.plugin.WebPlugin
  src/main/resources/webui/NotesScreen.js, notes.css, start.js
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
import org.kendar.llm.harness.plugin.MenuItem;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginMenu;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.plugin.SettingField.Type;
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
            new PluginMenu("/webui/", List.of(new MenuItem("list", "Notes", "📝", 50, "NotesScreen.js")), "notes.css", "start.js"));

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
- `describe()` is mandatory. With nothing to set, `PluginDescriptor.of("What it does.")` is enough; a missing part is `null`.
- When both halves declare a menu, the one found first counts: declare it once, or the same in both.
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

/** The web half: the endpoints under /api/plugins/notes/ that the screen calls. */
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
- `c.events().push(user, type, data)` reaches the browsers of the user, on every node of a cluster.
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

## 7. A screen in the main menu

A plugin adds a screen with a menu item: the web application puts the entry in its main menu and shows the component of the
plugin in the main view. There is no other way to add one. A component is a [Vue 3](https://vuejs.org) object with a
`template`, in a JavaScript module: nothing is compiled.

| `PluginMenu` | |
|---|---|
| `root` | the resource folder in the jar, such as `/webui/` |
| `items` | at least one `MenuItem` |
| `style` | a stylesheet in the folder, for all the items; may be `null` |
| `script` | a module in the folder that runs once after the sign-in, with every screen closed; may be `null` |

| `MenuItem` | |
|---|---|
| `id` | unique in the plugin, `[a-z][a-z0-9-]*`. `<plugin>/<id>`, here `notes/list`, is the key of the item in the scripts |
| `label`, `icon` | the entry; the icon is one or two characters (an emoji), or `null` |
| `order` | the items of all the plugins are sorted by it, the lowest first; Flows, Tasks and Runs have 10, 20 and 30 |
| `component` | the module whose default export is the component |

`webui/NotesScreen.js`:

```js
import {api, onMounted, onUnmounted, post, ref} from '../../../host.js';
import {onAdded, seen} from './start.js';

export default {
  props: {me: {type: Object, required: true}, param: {default: null}},
  setup() {
    const greeting = ref(''), notes = ref([]), text = ref(''), error = ref('');
    async function load() {
      const r = await api('/api/plugins/notes/notes');
      greeting.value = r.greeting;
      notes.value = r.notes;
    }
    async function add() {
      error.value = '';
      try {
        await post('/api/plugins/notes/notes', {text: text.value});
        text.value = '';
        await load();
      } catch (e) { error.value = e.message; }
    }
    let stop = null;
    onMounted(() => { seen(); stop = onAdded(load); return load(); });
    onUnmounted(() => stop());
    return {greeting, notes, text, error, add};
  },
  template: `
  <section class="notes" aria-label="Notes">
    <h2>{{ greeting }}, {{ me.name }}</h2>
    <form @submit.prevent="add">
      <input type="text" v-model="text" aria-label="New note" />
      <button class="btn-primary" type="submit">Add</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <ul><li v-for="(n, i) in notes" :key="i">{{ n.text }}</li></ul>
  </section>
`,
};
```

`webui/start.js` counts the notes added while the screen is closed, by a tool or in another tab:

```js
import {updateItem, url} from '../../../host.js';

const listeners = new Set();
let count = 0;

function show() {
  updateItem('notes/list', {badge: count, badgeLabel: count + ' new notes', notice: count ? 'You have new notes' : null});
}

/** The user looks at the notes. */
export function seen() { count = 0; show(); }

/** Calls fn after each new note; returns the function that stops it. */
export function onAdded(fn) { listeners.add(fn); return () => listeners.delete(fn); }

new EventSource(url('/api/plugins/notes/events')).addEventListener('added', () => {
  if (listeners.size) listeners.forEach(fn => fn());
  else { count++; show(); }
});
```

`webui/notes.css`:

```css
.notes { padding: 1.5rem; max-width: 720px; }
.notes form { display: flex; gap: 0.5rem; margin: 1rem 0; }
.notes li { border-bottom: 1px solid var(--border); padding: 0.4rem 0; }
```

### What `host.js` offers

`host.js` is the only file of the web application a plugin may import; every other one changes without notice. The files of
a plugin are at `plugins/<id>/ui/`, so the path is `'../../../host.js'`, with one more `../` for each folder below it.

| Export | Use |
|---|---|
| everything of Vue | `ref`, `computed`, `onMounted`, ... Do not ship another copy of Vue |
| `api(path, options)`, `post(path, body)`, `put(path, body)`, `del(path)` | a call with the session of the user; returns the JSON, throws an `Error` with the message of the server and its `status` |
| `url(path)` | the same address for an `EventSource`, a link or a download |
| `toast(text, type)` | a short message; type `'success'` or `'error'` |
| `openItem(key, param)` | opens a menu item, of this or another plugin |
| `updateItem(key, fields)` | changes what the menu shows of an item, also while its screen is closed |
| `KeyValueTable`, `ToolPicker`, `wildcard` | the table of names and values, the tree of tools, and the match of its patterns |

- Write addresses as `/api/...` and pass them to `api` or `url`: the application may run under a context path.
- The component gets two props: `me`, the signed-in user (`id`, `name`, `role`), and `param`, what `openItem` was called with, or `null`
  when the user chose the menu entry. `openItem` always makes a new screen, also for the item already open.
- `updateItem` changes only the fields it is given: `badge` (a number after the label; nothing for 0), `badgeLabel` (the same for
  a screen reader), `notice` (a line in the chat with a button that opens the item) and `hidden` (out of the menu).
- Module state is kept while the user moves between the screens; what a component starts it must stop in `onUnmounted`.
- `me.role` only decides what to show. The endpoint checks the rights of the user, as in [step 4](#4-the-web-half-endpoints-and-storage).
- A component that fails shows its error in its own view, and the rest of the application goes on. The browser console has the
  whole error.
- Show text of users with `{{ }}`, never with `v-html`: what it runs has the session of whoever looks at it.

### Styles and files

- The stylesheet applies to the whole application: start every selector with a class of the plugin, as `.notes` above.
- Use the variables of the application (`--bg`, `--surface`, `--surface2`, `--border`, `--accent`, `--text`, `--text-muted`, `--green`, `--red`,
  `--yellow`) and its classes (`btn-primary`, `btn-sm`, `btn-danger`, `card`, `muted`, `small`, `empty`, `error`, `badge`, `field`).
- The files are served **without sign-in** at `/plugins/<id>/ui/`, so they must not contain secrets. Only the declared
  folder of the jar is served, and nothing while the plugin is off.
- File and folder names use letters, digits, `.`, `_` and `-`, and do not start with a dot.
- The `Content-Security-Policy` of the web application holds: scripts, styles, images and calls come from this server only. No
  CDN, no inline script, no `data:` image.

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
screens and document readers refuse, its hooks do nothing (except `AUDIT`), and all work again when it is back on. The tools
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

The same module runs a screen, with the real scripts of the web application on a simulated page and canned answers:

```java
@Test
void aNoteIsAdded() {
    UiStub server = new UiStub()
            .answer("GET", "/api/plugins/notes/notes", 200, "{\"greeting\":\"Your notes\",\"notes\":[]}")
            .answer("POST", "/api/plugins/notes/notes", 200, "{\"text\":\"hello\"}");
    try (UiPage page = UiPage.screen(server, new NotesWebPlugin(), "list", "{me: {id: 'ann', name: 'Ann', role: 'user'}, param: null}")) {
        assertEquals("Your notes, Ann", page.text(".notes h2"));
        page.type(".notes input", "hello");
        page.click("Add");
        assertEquals("[{\"text\":\"hello\"}]", server.sent("POST", "/api/plugins/notes/notes").toString());
    }
}
```

`UiPage.application(server)` opens the whole web application instead, to test the menu, the badge and `start.js`;
`server.push("notes", "added", "{}")` sends an event of the plugin; `UiTemplates.compile(...)` finds a template that does not
compile, `UiTemplates.patterns(...)` an input `pattern` that a browser ignores. There is no layout and no
browser policy there: look at the screen in a browser too. The tests of
[jllm-workflow-web](../../libs/plugins/jllm-workflow-web/src/test/java/org/kendar/llm/workflowweb) are complete examples.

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
| `The screen X failed: ...` in the view | the component threw, or its file or one it imports is missing; the browser console has the whole error |
| The menu entry is missing | the plugin is off or not loaded, or its script hid the item |
| A part of a screen is empty | its template does not compile: look at the browser console |
| A file of the screen is a 404 | it is outside the declared folder, or its name has other characters than letters, digits, `.`, `_`, `-` |
| `ClassCastException` between equal class names | a `jllm-*` jar is packed inside the plugin |

The start log has one line that sums up what loaded: `plugins loaded: [...], disabled: [...], not listed: [...]`.
