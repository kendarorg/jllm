(function () {
    'use strict';

    /*
     * Help texts of the (i) buttons, as 'scope.Label' (scope = step key) or '*.Label' (any step). Another script can
     * add or override texts with JllmSetup.help.add({...}).
     */
    window.JllmSetup.help.add({
        // Shared
        '*.Name': 'The name used to refer to this entry elsewhere in the settings. Keep it short; it must be unique in its list.',
        '*.Password': 'Password of the account. It is kept in memory for this session and is not written to the generated files.',
        '*.User': 'Database user the connection logs in with.',
        '*.JDBC URL': 'JDBC connection string of the SQL database, for example jdbc:postgresql://host:5432/jllm.',
        '*.Folder': 'Folder on the machine running this wizard. It may not exist on the machine where jllm will run; type the path as jllm will see it.',

        // Start source
        'source.Folder': 'Folder holding existing jllm settings to start from.',
        'source.JDBC URL': 'Database holding existing jllm settings to start from.',

        // Start
        'start.Interface': 'Web application: the multi-user jllm-web server. Command line: the single-user jllm-cli.',
        'start.Where apply writes': 'Where Apply stores the finished settings: a folder of files, or a SQL database (web only).',
        'start.Folder': 'Folder Apply writes the settings files into. The existing files there are backed up first.',
        'start.Main level': 'How strict the generated setup is.\nQuick: jllm defaults, for testing.\nStandard: defaults, and review flags anything weaker.\nHardened: follows the hardened configuration guide; review flags every weaker setting.',
        'start.Idle minutes before a sandbox is cleaned up': 'A sandbox with no activity for this many minutes is stopped and removed. Empty keeps the jllm default.',
        'start.Backup retention, days': 'How many days jllm keeps the backups it makes of sandbox state. Empty keeps the jllm default.',
        'start.Older backup images kept (0 = only the newest)': 'How many older backup images are kept besides the newest one. 0 keeps only the newest.',
        'start.Auth mode': 'How users sign in to the web application: local passwords, an OIDC single sign-on provider, or both.',
        'start.Issuer': 'Issuer URL of the OIDC provider, the address that serves /.well-known/openid-configuration.',
        'start.Client id': 'Client id registered for jllm at the OIDC provider.',
        'start.Public URL of jllm': 'Address users reach jllm at. The provider redirects back to it after sign-in, so it must match the redirect registered there.',

        // Model selection
        'providers.Type': 'The API family of the model provider. It decides the default address and how the key is sent.',
        'providers.Model': 'Model id exactly as the provider names it, for example claude-sonnet-5-5.',
        'providers.Base URL': 'Address of the API. Leave empty for the provider default; set it for a proxy or a local server.',
        'providers.Thinking level': 'How much extended reasoning the model is asked to do. Higher is slower and costs more.',
        'providers.Prompt caching (cache_control)': 'Marks the stable part of the prompt as cacheable so repeated turns are cheaper and faster. Anthropic only.',
        'providers.API key environment variable': 'Name of the environment variable jllm reads the key from. The key itself is never stored in the settings.',
        'providers.Key for the test only': 'Key used once for the connection test. It is not saved and not written to any file.',

        // Plugins
        'plugins.Folder with plugin jars': 'Folder jllm scans for plugin jar files. The jars found are listed below to enable one by one.',
        'plugins.Enabled': 'Whether jllm loads this plugin.',
        'plugins.Public URL of jllm': 'Address users reach jllm at. A login of a plugin sends the browser back to it, so it must match the redirect registered at that service.',
        'plugins.Description': 'One line telling the model when to use the skill.',
        'plugins.Skill file': 'Markdown file holding the skill instructions.',

        // API and MCP
        'integrations.Kind': 'The kind of tool source: an MCP server over HTTP or a local command, or a REST API described by an OpenAPI document.',
        'integrations.Server URL': 'Address of the MCP server.',
        'integrations.Authorization header': 'Value sent as the Authorization header, for example "Bearer ${TOKEN}". Prefer an environment variable reference to a literal secret.',
        'integrations.Uses OAuth': 'The server signs users in with OAuth; each user authorizes it on first use.',
        'integrations.Command': 'Executable that starts the MCP server and talks over standard input and output.',
        'integrations.Arguments': 'Arguments passed to the command, separated by spaces.',
        'integrations.Environment': 'Environment variables given to the command, one NAME=value per entry.',
        'integrations.OpenAPI address': 'URL of the OpenAPI document describing the REST API.',
        'integrations.OpenAPI file': 'Local OpenAPI document describing the REST API.',
        'integrations.Base URL': 'Address calls are sent to. Empty uses the server listed in the OpenAPI document.',
        'integrations.Headers': 'Headers added to every call, one Name: value per entry, for example an API key header.',

        // Docker catalog
        'catalog.Mode': 'Isolated images run without network (docker-isolated roles). Exposed images run with network (docker-open roles).',
        'catalog.Image': 'Docker image reference, for example eclipse-temurin:21.',
        'catalog.Digest (optional)': 'Content digest (sha256:...) the image must match. Pinning it makes sure the same image is always used.',

        // Roles
        'roles.Deny': 'Tool patterns always refused. A deny wins over ask and allow.',
        'roles.Ask': 'Tool patterns that need the user to approve each call.',
        'roles.Allow': 'Tool patterns that run without a question.',
        'roles.Sandbox image': 'Docker image the command line sandbox runs in.',
        'roles.Sandbox': 'Where the role\'s files and shell run.\nNone: no files, no shell.\nShared local: host processes in the chat folder.\nDocker isolated: hardened container, no network.\nDocker open: standard container.',
        'roles.Scope': 'Whether the sandbox is kept per chat or shared by all chats of a user.',
        'roles.Images': 'Catalog images this role may use, separated by commas.',
        'roles.Default image': 'Image used when the chat does not pick one.',
        'roles.Network': 'Network access of the sandbox container.',
        'roles.Set a spend limit for each user': 'Limits what each user of the role may spend on model calls.',
        'roles.Limit (USD)': 'Spend allowed per user in each period, in US dollars.',
        'roles.Period': 'Time span the spend limit is counted over.',
        'roles.Warn at (%)': 'Percentage of the limit at which the user is warned.',
        'roles.When reached': 'Block stops the user\'s model calls; Warn only keeps them going.',
        'roles.Tools': 'Tools the role may use, as patterns separated by commas.',
        'roles.Approval': 'How tool calls are approved.\nAsk: the harness policy.\nAlways ask: no mode waives a question.\nOff: no prompts.\nWhitelist: listed tools run without a question.',
        'roles.Read only': 'The role may read files and run safe tools but not change anything.',
        'roles.Unattended': 'The role runs without a person at the keyboard, so nothing can wait for an answer.',
        'roles.Per tool pattern': 'Approval rules per tool pattern, overriding the general approval.',
        'roles.Settings (JSON object)': 'Other settings of the role as a JSON object. Sandbox, spend and rate limits are set in the fields above.',
        'roles.API requests per minute': 'Most API requests one user may send in a minute. Empty or 0 means no limit.',
        'roles.Chat turns and flow runs per hour': 'Most chat turns and workflow runs one user may start in an hour. Empty or 0 means no limit.',
        'roles.Runs in flight at once': 'Most runs of one user executing at the same time. Empty or 0 means no limit.',
        'roles.Tool calls per day, all chats': 'Most tool calls one user may make in a day across all chats. Empty or 0 means no limit.',
        'roles.Sandbox minutes per day': 'Sandbox running time one user may use in a day. Empty or 0 means no limit.',
        'roles.Upload bytes per day': 'Bytes one user may upload in a day. Empty or 0 means no limit.',
        'roles.Chats owned in total': 'Most chats one user may own. Empty or 0 means no limit.',

        // Users
        'users.User id': 'Sign-in id of the user. It cannot be changed later.',
        'users.Role': 'The role that decides what the user may do.',
        'users.Email': 'Email address of the user, used for contact and for matching an OIDC account.',
        'users.Expiry': 'Date after which the account stops working. Empty means it never expires.',
        'users.Disabled tools': 'Tools this user cannot use even if the role allows them, separated by commas.',
        'users.Disabled skills': 'Skills this user cannot use even if the role allows them, separated by commas.',

        // Review
        'review.Database': 'SQL dialect of the database holding the settings.',

        // Run command
        'run.Database': 'SQL dialect of the database holding the settings; it decides the JDBC options in the command.',
        'run.jllm-web jar': 'The jllm-web jar the command starts.',
        'run.jllm-cli jar': 'The jllm-cli jar the command starts.',
        'run.Web port': 'TCP port the web application listens on.',
        'run.Small model (--small-model)': 'Starts the command line with the small model option for cheaper, faster side tasks.',
        'run.Trust project (--trust-project)': 'Skips the question whether the project folder is trusted. Use only for folders you control.'
    });
})();
