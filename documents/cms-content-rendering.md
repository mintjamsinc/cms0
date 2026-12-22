# CMS Content Rendering

How the CMS turns stored content into what it serves over the web. The goal is
that authors keep content under **natural file names** (e.g. `index.md`) and the
platform renders it through a template, without per-file boilerplate.

## The three layers

A single request is resolved through three independent concepts:

| Layer | Example | Meaning |
| --- | --- | --- |
| **Source resource** | `index.md`, `about.md` | The stored file. Its extension is the *source format*. |
| **Output extension** | `.html`, `.rss` | The *representation* the client asks for. |
| **Template** | `article.html` | Selected by the binding + output extension; renders the source. |

So `GET /foo/index.html` is served by rendering the stored source `/foo/index.md`
through the template bound to it, for the `html` representation. The same source
can be exposed at several outputs (e.g. `index.html` and `index.rss`).

## The site configuration

`/content/WEB-INF/web.yml` configures a workspace's web requests: welcome
files, default response headers, filters, error pages and source extensions.
The file is optional. A workspace without it, or with an empty one, is served
as if it held:

```yaml
welcomeFiles: ["index.html", "index.gsp"]
defaultResponseHeaders:
    Content-Type: "text/html; charset=utf-8"
```

That means no filters, no error pages, and the source extension `md`. A file
that exists is used as written. A key it leaves out keeps its own default
(`welcomeFiles`, `sourceExtensions`) or is off (`defaultResponseHeaders`,
`filters`, `errorPages`). A file that exists but cannot be parsed, or that the
visitor's session cannot read, fails every web request of the workspace. It
is never taken for a missing file, because its filters and error pages must
not be skipped. The MCP tool `explain_web_render` reports which case applies.

The CMS places a default `web.yml` in a workspace that has none when it starts.
It never overwrites or removes an existing one, so your changes stay across
restarts and upgrades.

## Welcome files

A request for a folder is served by the first of `welcomeFiles` that resolves
inside it, the way a request for that file by name would resolve (a stored
file, a script, or a source rendered through a template):

| Request | Answer |
| --- | --- |
| `/docs/?lang=en` | The welcome file (`/docs/index.gsp`), at `/docs/?lang=en`: the address and the query string stay as requested. |
| `/docs?lang=en` | A redirect (302) to `/docs/?lang=en`, so that relative references in the welcome file resolve against the folder. Other methods than GET and HEAD answer 404. |
| `/docs/` with no welcome file | 404. |

The welcome file is mapped before the rest of the request is handled, so the
`WEB-INF` and descriptor protection, the filters and the error pages see its
path (`/content/docs/index.gsp`), as if it had been requested by name. The
script sees the request as sent: `request.requestURI` ends with `/docs/`.
When a filter points a request at a folder, or a script includes one, the
welcome file is served in its place in the same way.

## Source extensions

`/content/WEB-INF/web.yml`:

```yaml
sourceExtensions:
  - md
```

When a request for an output representation (e.g. `index.html`) has no direct
match, the resolver also looks for a stored source whose base name carries one of
these extensions (`index.md`). Defaults to `md`.

The legacy convention — a node named exactly `index` (no extension) carrying a
`web.template` property — keeps working unchanged.

## Binding content to a template

Resolved in priority order:

1. **Per-file** — a `web.template` property on the file's `jcr:content` (set via
   the Inspector). Output extensions are unrestricted.
2. **Per-folder** — the nearest ancestor folder's `.web.yml` descriptor, which
   binds files by glob so a whole folder renders without touching each file.

### Folder descriptor (`.web.yml`)

Place a file named `.web.yml` in a folder:

```yaml
render:
  - match: "*.md"        # glob over the file name (*, ? supported)
    template: "article"  # /content/WEB-INF/templates/article(.html).<scriptExt>
    output: [html, rss]  # optional; allowed output extensions, empty = any
```

Rules are evaluated nearest-folder-first, first match wins. A descriptor that is
missing or malformed simply binds nothing (it never breaks serving).

## Raw sources are not exposed

A templated source requested at its own source extension (e.g. `/foo/index.md`)
is **not** served raw — it is authoring input, and its rendered output is reached
at the output extension (`/foo/index.html`). A plain file that carries a source
extension but has **no** template binding (e.g. a downloadable `readme.md`) is
still served as-is.

## Reserved names and `.well-known`

`.web.yml` is configuration and is never served over the web. This protection is
keyed on the **reserved name**, deliberately **not** on a "leading dot" rule, so
dot-prefixed paths such as `/.well-known/` (ACME / Let's Encrypt) remain publicly
served.

## Telling clients how a file renders

Clients (notably the text editor's preview) cannot see a folder-descriptor
binding, so the server reports the effective decision on the GraphQL `Node`:

```graphql
node(path: "/content/foo/index.md") {
  webRender {
    templated       # served as rendered output?
    fromDescriptor  # bound via a folder .web.yml (vs a per-file property)?
    source          # source extension the name carries (e.g. "md"), or null
    outputs         # allowed output extensions; empty = any
    documentRoot    # the nearest site document root, or null
  }
}
```

This is computed by the same resolver used for serving
(`WebRenders.resolveBinding`), so the editor preview always matches what the CMS
actually serves.

## Form posts in scripts

A script reads the parameters of a request with `WebAPI.getParameter(name)`:
`getString()` for a field or a query parameter, `getFile()` for an uploaded
file. The body of a `multipart/form-data` request is read when the script first
asks for a parameter, not before. A script that never asks leaves the body
unparsed, so it can refuse multipart (or read `request.inputStream` itself)
without the upload being parsed or stored.

The servlet API's `request.getParameter(name)` also returns the text fields of a
multipart form (files are not parameters), and reads the body to do so, within
the same limits; a body over them fails with an `IllegalStateException` there.
A script that wants to leave the body unread uses neither. `getString()` of a
file without a character set reads it as UTF-8.

When a request has been answered, the server reads and discards what is left
of its body, up to 32 MB, before it completes the response; otherwise a
browser that is still sending sees a broken connection instead of the answer.
This holds for every request, a refusal (`401`, `413`, `503`) included. A
larger remainder is not read, and the connection is closed.

Reading a multipart body stops at **10 MB** (files and fields together) and at
**100 parts**, with `org.mintjams.script.web.WebRequestTooLargeException`. Every
later `getParameter` call throws the same exception. A script may catch it and
answer as it likes. If it is not caught, the request is answered `413` and the
log gets one warning line with the path, not an error. A part of up to 10 KB is
kept in memory; a larger one is written to the node's temporary directory (see
[clustering.md](clustering.md), *Architecture*). All are removed when the script
ends.

The limits are not settings. Larger files are sent in chunks, each a request of
its own, with the upload mutations ([uploads.md](uploads.md)) or an endpoint of
the script's own.

## The servlet API in scripts

Scripts see the request, the response, the session and the servlet context
(`request`, `response`, `session`, `application`) as Jakarta Servlet 6.1
objects. A script that names their types imports them from `jakarta.servlet`
(`import jakarta.servlet.http.HttpServletRequest`); a script that uses them
without naming a type needs nothing. The request attributes the container sets
have `jakarta.servlet` names as well: a script included with
`WebAPI.include` finds the path it was included under in
`jakarta.servlet.include.request_uri`.

## Implementation

- `WebRenders` — shared binding resolver (source extensions, per-file property,
  folder descriptors). Used by both web serving and GraphQL.
- `WebResourceResolver` — request-time resolution (source lookup, output
  selection, raw-source hiding) on top of `WebRenders`.
- `CheckProtectedAction` — keeps `.web.yml` private while leaving `.well-known`
  served.
- `NodeMapper` — exposes the `webRender` descriptor on file nodes.
- `WebAPI` — reads a multipart body on demand (`request.getParts()`), within the
  limits above;
  `HandleErrorAction` answers an uncaught `WebRequestTooLargeException` with `413`.
- `UnreadBodyDrain` — reads what is left of a request body once it has been
  answered (an HTTP whiteboard preprocessor, so every servlet is covered).
- `CmsService` — registers the servlet of `/bin/cms.cgi` with the multipart
  settings (memory threshold, temporary directory, size and part limits).
