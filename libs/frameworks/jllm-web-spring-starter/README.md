# jllm-web-spring-starter

Spring Boot starter for the web API. It holds everything that is Spring: the `@RestController` classes, the
interceptors and the auto-configuration. Each controller only binds the request, calls the framework-free handler of
[jllm-web-commons](../../web/jllm-web-commons/README.md) and translates the result; there is no business logic here.

```
jllm-harness  <-  jllm-web-commons  <-  jllm-web-spring-starter  <-  jllm-web
```

Add `org.kendar.llm:jllm-web-spring-starter`. Its auto-configuration (`JllmWebAutoConfiguration`, registered in
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`) is all that is needed.

## What it registers

| Bean | Role |
|---|---|
| `JllmProperties`, `OidcProperties` | the `jllm.*` and `jllm.auth.*` properties, bound from the environment |
| `ModelClient`, `AgentHarness`, `WebPluginHost` | from `HarnessFactory`; the application must supply a `ConfigProvider` bean that is a `VirtualConfigProvider` (SQL or server-only files; without it the start fails): settings, instructions, agents, skills and plugin storage come from it, never from a working or chat directory. Beans of the application (e.g. from [jllm-sql-spring-starter](../jllm-sql-spring-starter/README.md)) for `SettingsSink` (stored settings, joined last), `ChatSessionStore`, `SubAgentRunLog`, `MnemonicStore` and `StateStore` replace the file defaults. `jllm.chats-dir` is the folder of the chat directories; the start fails when a server file is inside it |
| `WebAuthentication`, `ChatAccess`, `HarnessIdentity` | defaults (`@ConditionalOnMissingBean`): nobody signs in, no chat is visible, no tool is allowed |
| `Gate`, `WebConfig` | the `/api/**` and `/api/admin/**` interceptors, delegating to `Gate`. `ApiInterceptor` strips the context path, takes the chat id from the matched handler pattern variable (`/api/chat/{id}/...`), and while a user is on the default password answers `403 password_change_required` (loopback exemption only when `server.address` is a loopback address and `jllm.web.enforce-password-change-on-loopback` is not true) |
| `SecurityHeadersFilter` | `Content-Security-Policy` (`jllm.web.content-security-policy`: blank = built-in, `off` = none), `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer` |
| `ChatApi`, `FilesApi`, `OAuthApi`, `PluginApi`, `PluginPages` | the handlers |
| `ChatController`, `FilesController`, `OAuthController`, `PluginController` | `/api/chat/**`, `/api/chat/{id}/fs/**`, OAuth, `/api/plugins/**` |
| `PluginPageController` | `GET /api/plugins` and the static files of the plugin pages, `/plugins/{id}/ui/**`: public, with a policy of their own (sandboxed, framed by the web UI only) that `jllm.web.content-security-policy` does not change |
| `AuthController`, `OidcController`, `MeController`, `AdminController`, `PluginSettingsController` | mounted when the application defines the matching `AuthApi`, `OidcApi`, `MeApi`, `AdminApi` or `PluginSettingsApi` bean (they need the user, role and skill repositories, which the application chooses) |

## SQL store

The stores (users, roles, chats, tokens, settings) are beans of the application. With
[jllm-sql-spring-starter](../jllm-sql-spring-starter/README.md) on the class path they live in SQL: SQLite by default,
MySQL or PostgreSQL by `jllm.sql.url` (`jdbc:mysql:` / `jdbc:postgresql:`); `jllm.store=file` turns it off. The MySQL and
PostgreSQL drivers are not bundled: fetch them with `dist/template/fetch-sql-driver` (`.sh`, `.ps1`, `.cmd`). Tokens are
encrypted with `JLLM_TOKEN_KEY` when set.

## Translation

| Handler | Spring |
|---|---|
| `ApiException` | `ApiExceptionAdvice`: the status with `{"error": message}` |
| `EventSink` | `SseSink` over an `SseEmitter` (timeout 30 min); `Heartbeats` drives the ping every `ChatApi.HEARTBEAT_MS` and stops with the stream |
| `UploadedFile` | `MultipartFile` |
| `ByteStream` | `StreamingResponseBody` with `Content-Disposition`, type and length |
| `Reply`, `CookieOut` | `ResponseEntity`, `Set-Cookie` through `ResponseCookie` |
| `Cookies` | the servlet cookies (`Requests`) |

## Component scanning

The classes of `org.kendar.llm.web.spring` are registered by the auto-configuration, which knows which of them apply.
An application whose own package is a parent of it (as `jllm-web` is) must not scan them too: see the
`@ComponentScan` exclude filter of `JllmWebApplication`.

Tests: `ChatControllerTest`, `FilesControllerTest`, `FilesControllerJailTest`, `WebSecurityFixesTest` (HTTP level), `SecurityHeadersFilterTest`,
`JllmWebAutoConfigurationTest` (boots with no bean of the application) (`mvn -pl web/jllm-web-spring-starter -am test`).
