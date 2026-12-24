# UI tests without a browser (GraalJS + simulated DOM, in JUnit)

Goal: run the shipped UI scripts in the normal `mvn verify`, on Windows, Linux and macOS, with no browser, no Node and
nothing downloaded by the tests.

## Step 1: pure modules
- [x] `UiRuntime` test helper: a GraalJS context that loads the shipped ES modules from the class path, with a Java-driven
  event loop (timers, promises) that never sleeps longer than needed and fails on unhandled errors
- [x] tests: `markdown`, `flowModel`, `flowCheck`, `flowLayout`, `pluginBridge`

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

## Finish
- [x] full `jllm-web` test run
- [x] documented where the tests are described

## Not covered, needs a real browser
CSS, layout, scrolling, `FlowCanvas` geometry, CSP enforcement, isolation of the plugin iframe.

## Later
- `TasksPanel` and the other administration tabs
- `UiApplicationTest` takes about 35 s, most of it the start of the server and the first load of the page
- Setup wizard and eval runner pages (classic scripts, global Vue)
