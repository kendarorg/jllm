# Legal page templates

Placeholders for the legal pages the web UI can show and ask users to accept (`jllm.web.legal.*`, see
[Open test recipes](../enterprise/open-test-recipes.md#legal-pages)). **They are templates, not legal text**: jllm ships
no legal claims, and nothing here replaces advice from your legal advisers.

1. Copy the four files to the folder named by `jllm.web.legal.dir` (default `legal`, relative to the working directory).
2. Replace the placeholders and have the text reviewed and approved by legal.
3. Set `jllm.web.legal.enabled=true`. The server refuses to start when the folder holds none of the files.

A page that is missing is not shown. Editing a file needs no restart: the text is read again when it changes, and
everybody is asked to accept the new text (the version is the hash of the texts, or `jllm.web.legal.version`).
The page format is a small markdown subset: headings, lists, paragraphs, bold, italic, code, links (`https:`, `http:`,
`mailto:`); raw HTML is not rendered.
