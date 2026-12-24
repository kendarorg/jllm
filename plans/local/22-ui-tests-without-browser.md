# UI tests without a browser (GraalJS + simulated DOM, in JUnit)

Goal: run the shipped UI scripts in the normal `mvn verify`, on Windows, Linux and macOS, with no browser, no Node and
nothing downloaded by the tests.

## Step 1: pure modules
- [x] `UiRuntime` test helper: a GraalJS context that loads the shipped ES modules from the class path, with a Java-driven
  event loop (timers, promises) that never sleeps longer than needed and fails on unhandled errors
- [x] tests: `markdown`, `flowModel`, `flowCheck`, `flowLayout`

## Step 2: spike, then components
- [x] linkedom vendored under the resources of the test driver (version, licence, SHA-256 noted next to it; never in a shipped jar)
- [x] spike, the go/no-go: mount `ApprovalDialog` with the shipped Vue, click Approve, assert the POST
- [x] fake `fetch` and `EventSource`; tests: `ApprovalDialog`, `SignIn`, `MessageStream`, `ChatComposer`

## Step 3: the whole app against a real server
- [x] `fetch` and `EventSource` over `HttpClient` to a booted `jllm-web`, fake LLM
- [x] flows: refused and good sign-in, new chat, message and streamed answer, tool approval

## Step 4: role editor and flows
- [x] `RoleEditor` as a component, and create, edit, save and read back a role on the real server
- [x] `FlowsPanel`: open, change, save, new, refused, start, run overlay, copy, delete
- [x] every component template compiles (found `FlowStepForm` and `TasksPanel` broken, fixed)

## Step 5: settings forms of the plugins
- [x] the driver moved to its own test-only module, `libs/web/jllm-test-ui`
- [x] `UiPluginForm`: the shipped form on the real settings API, scripts found in the source tree
- [x] a form test in every plugin with settings: js (also per role), dockerjs, trace, workflows, workflow-web

## Step 6: screens of the plugins
- [x] menu items of a plugin: `UiPage.screen` for one component, `UiPage.application` with `UiStub.plugin` or a real server
- [x] Flows, Tasks and Runs moved to `jllm-workflow-web` with their tests; `TasksPanel` and the Runs screen have tests too
- [x] badge, chat notice, opening an item with a parameter, a failing component, a context path (`UiPluginMenuTest`)
- [x] the sandboxed frame for plugin pages is gone, with its bridge and tests: a menu item is the only way to add a screen
- [x] the files of a plugin have the security headers of the web UI; escapes (dots, encoded and double-encoded, backslash,
  absolute URL, very long path) tested on the declared paths, the catalogue and the real route
- [x] sign-in through the identity provider under a context path (`OidcTest`)
- [x] `UiStub.hold`: a late answer, for what the user does while a screen loads
- [x] looked at once in headless Chrome with the `fake` model under `/jllm`: start and answer a flow, create, copy and delete
  flows with their dialogs, save and run a task, edit a role, failing screens, the example of the plugin guide; no CSP violation

## Finish
- [x] full `jllm-web` test run
- [x] documented where the tests are described

## Not covered, needs a real browser
CSS, layout, scrolling, `FlowCanvas` geometry, CSP enforcement.

## Later
- the other administration tabs
- `AdminPanel`: the `pattern` of the new user name is refused by Chrome (`-` needs a backslash), so the field is not checked there
- flows: the title of a question shows `{{input.x}}` unrendered (`FlowRequests.buildQuestion`); the rendered text is below it
- `UiApplicationTest` takes about 35 s, most of it the start of the server and the first load of the page
- Setup wizard and eval runner pages (classic scripts, global Vue)
