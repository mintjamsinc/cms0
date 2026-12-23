# MCP server

The CMS is an MCP (Model Context Protocol) server. An AI client such as Claude
connects to a workspace and works in it with tools — browse, read, search,
diagnose, and (when allowed) change content — as the user who connected it.

```
POST /bin/mcp.cgi/{workspace}          the MCP endpoint
     /bin/mcp.cgi/{workspace}/…        the authorization flow a client goes through to connect
```

This document covers how to connect, what the tools do, what an MCP client is
and is not allowed to do, and why it is built the way it is.

## Quick start

1. Sign in to the CMS, open **Preferences › MCP Connection** on the desktop of the
   workspace to connect, and press **Turn on**. Tick **Allow clients to change content** if the client
   has to do more than read.
2. Copy what the page shows and give it to the client:

   - **Claude desktop app, claude.ai** — copy the **Server URL** and paste it
     into *Settings › Connectors › Add custom connector*.
   - **Claude Code** — copy the command and run it in a terminal:

     ```bash
     claude mcp add --transport http cms-prod-web https://cms.example.org/bin/mcp.cgi/web
     ```

3. The browser opens on a page of the CMS that names the client and what it
   will be allowed to do. Press **Allow**. There is no token to copy.
4. Ask. "Why does `/content/docs/index.html` return 404?" is answered by one
   call to `explain_web_render`.

The client keeps working as you after you sign out of the browser — which is
what lets it wait for something, or watch over it — until you press **Turn
off** in Preferences.

A connection is per workspace: turn it on for `system` and for `web`
separately, and connect each as its own server.

Claude's desktop app and claude.ai connect from Anthropic's network, not from
your computer, so they reach only a CMS that is reachable from the internet
(see *Behind a reverse proxy* for what that takes). Claude Code connects from
the computer it runs on.

### Server names

A client knows each server by a name, and with more than one CMS — development,
staging, production — the name is what tells the client, and the person
approving its actions, which one a tool call is about to change. The command
Preferences shows names the server `cms-<server>-<workspace>`, where
`<server>` is `serverName` from `mcp.yml` when it is set (`prod`), and the host
name otherwise (`cms-example-org`). The same label is in the server's title and
at the start of the instructions it gives the client.

## Transport

The endpoint speaks MCP's Streamable HTTP transport in its simplest conforming
form.

| Request | Answer |
| --- | --- |
| `POST` with one JSON-RPC request | `200`, the response as `application/json` |
| `POST` with a JSON-RPC batch | `200`, an array of responses |
| `POST` with only notifications | `202`, no body |
| `GET`, `DELETE` | `405` — there is no server-initiated stream and no session to end |
| `OPTIONS` | `204` |

The server is **stateless**: it issues no `Mcp-Session-Id` and keeps nothing
between requests. `initialize` is answered from constants and every later
request carries its own credentials, so any cluster node can answer any
request and a restart loses nothing.

Protocol revisions `2025-11-25`, `2025-06-18`, `2025-03-26` and `2024-11-05`
are accepted. Only the `tools` capability is offered — no resources, prompts,
sampling or logging.

A request must be `Content-Type: application/json` (`415` otherwise) and at most
16 MB (`413`).

## Authentication

There is no anonymous access. An unauthenticated request is answered `401`; it
is never run as the guest user.

### The connection

Whether MCP clients may work in a workspace as a user is that user's own
switch: the **MCP connection**, in Preferences. It holds three things.

| | |
| --- | --- |
| **On / off** | While it is off no client can be authorized, and none that was works. Turning it off stops every client of that user in that workspace at once. |
| **Read, or read and change** | Whether clients may use the tools that change content, and GraphQL mutations. It can be changed while clients are connected and applies to their next call. |
| **Connected clients** | The clients authorized since it was turned on, for the user to look at. |

The connection is kept with the user's other preferences of the workspace it
belongs to, at `/home/users/<user>/preferences/mcp`: every cluster node reads
the same answer, no other user can read it, and it goes when the user is
deleted. The user may read the node but not edit it — it is written with a
service session, through `setMcpConnection` and the authorization of a client
only — so every change made there is in the history. Deleting the node is how an
administrator turns someone's connection off.

The folder above it is still the user's own. A user who sets out to can rename
`preferences`, make another one and write a node of that name in it, and that
is not recorded. It gives them nothing they do not have — a client works as the
user it belongs to, whatever the node says — but the history is a record of
what was done through the platform, not proof against its own user.

Connections that an earlier version kept in `/var/mcp/connections` are moved
there when a workspace starts. They stay on, and their clients keep working.

Turning the connection on starts a new *generation*. Everything issued to a
client carries the generation it was issued under and is honoured only while
that is the current one, so nothing survives an off-and-on.

### The history

Who turned their connection on or off, allowed or disallowed changes, or
authorized a client, and when, is kept in the workspace for the administrators:

```
/var/mcp/history/{yyyy}/{MM}/{time}_{user}_{event}_{random}.json
```

```json
{
  "at": "2026-12-23T08:15:00.123Z",
  "user": "tanaka",
  "workspace": "system",
  "event": "clientAuthorized",
  "write": false,
  "client": { "name": "Claude", "redirectTarget": "https://claude.ai" }
}
```

| `event` | |
| --- | --- |
| `turnedOn`, `turnedOff` | The connection was turned on or off. |
| `writeAllowed`, `writeDisallowed` | Changes were allowed or disallowed while it was on. |
| `clientAuthorized` | The user approved a client, named in `client`. The name is the client's own claim. |

`write` says whether clients may change content after the event. Times are in
UTC. `/var/mcp` is closed to everyone but administrators, who read the files in
the Content Browser. A record is saved in one transaction with the change it is
about; a client whose authorization cannot be recorded is not authorized. An
administrator who deletes a user's node is not recorded. Records are never
removed by the platform, and stay when the user is deleted. What a client does
once it is connected is in the server log (see *Logging*).

### Authorizing a client

An MCP client is not a browser: it cannot follow the SAML redirect flow or hold
the session cookie. It connects through the authorization flow of the MCP
specification — OAuth 2.1 with PKCE — which hands the sign-in to a browser and
the result to the client, without the user handling a token.

```
GET  {endpoint}/.well-known/oauth-protected-resource     where to authorize
GET  {endpoint}/.well-known/oauth-authorization-server   how to authorize
POST {endpoint}/register                                 the client introduces itself
GET  {endpoint}/authorize                                the user approves, in the browser
POST {endpoint}/token                                    the client collects, then renews, its token
```

1. The client calls the endpoint and is answered `401` with a
   `WWW-Authenticate` header that names the metadata.
2. It reads the metadata and registers itself: a name, and the address the
   result is to be delivered to (dynamic client registration).
3. It opens the browser at `authorize`. The CMS signs the user in if they are
   not, checks that their connection to the workspace is on, and shows the
   approval page: the client's name, the server, the workspace, the user,
   what the client may do, and where the result goes.
4. On **Allow** the browser is sent back to the client with a one-minute
   authorization code, which the client exchanges at `token` — proving with
   PKCE that it is the one that started the flow — for an access token and a
   refresh token.

Each workspace endpoint is its own authorization server, so the workspace a
client is authorized for is the one in the URL it connected to.

The metadata is also served where a client looks for it by inserting the
well-known name in front of the endpoint's path
(`/.well-known/oauth-authorization-server/bin/mcp.cgi/{workspace}`). A reverse
proxy in front of the CMS has to pass `/.well-known/oauth-*` and
`/.well-known/openid-configuration/*` through as well as `/bin/mcp.cgi/`.

### What a client holds

| | Lifetime | |
| --- | --- | --- |
| **Access token** | `token.accessTtl` (1 hour) | Sent as `Authorization: Bearer …` with every call. |
| **Refresh token** | `token.refreshTtl` (90 days) from the approval | Exchanged for a new access token when the old one expires. It is not extended: after that time the user approves the client again, in the browser. |

Both carry the user's identity exactly as the sign-in established it, the
workspace, the generation of the connection and the time of the approval. They
are encrypted with the cluster-shared secret key (AES/GCM through the CMS
encryptor), like the cluster-portable authentication cookie, so they are
confidential, tamper-evident, and verifiable by any node without shared state.
Neither is stored on the server; neither says what the client may do.

On every call the server reads the user's connection and looks the user up:

- the connection is off, or has moved on to another generation → `401`;
- the approval is older than `token.notBefore` → `401`;
- the user has been disabled or deleted → the call fails as it would for
  anyone; a change to the user's roles applies to the next call;
- the connection is read-only, or `token.allowWrite` is `false` → the client
  is confined to the tools that change nothing.

The identity in a token is as old as the approval. Group memberships that come
from the identity provider at sign-in are therefore confirmed again when the
refresh token runs out, not before; `token.refreshTtl` is how long that may be.

The credentials of the flow are not interchangeable with each other or with the
authentication cookie. Each kind is tagged, and is accepted only as the kind it
is: a refresh token is not an access token, and neither restores a browser
session at `/bin/graphql.cgi`.

### Clients are not trusted to be who they say

Registration is open, as the specification requires, and a registration is not
stored: the client id is the registration itself, encrypted. A client's name
is therefore its own claim, and anyone can register a client named "Claude".
What cannot be chosen freely afterwards is where the authorization is
delivered. A redirect address is fixed at registration — `https`, `http` on
the loopback interface, or an application's own scheme — and the approval page
shows it, as does the list of connected clients in Preferences.

### The approval is guarded

- The page is plain server-rendered HTML with no script, and may not be framed.
- The decision must come from the page itself: same origin, and carrying the
  per-session value the page was rendered with. A reload of the result does
  not approve a second time.
- An authorization code is good for one minute and for one exchange, by the
  client it was issued to, at the address it was issued for.
- A request whose client and redirect address do not belong together is shown
  to the user as an error; nothing is sent to that address.
- Every approval is logged with the user, the workspace, the client's name and
  where the result was delivered — never a code or a token.

### The browser login

A request without a bearer token is authenticated by the CMS login of the
browser (session or authentication cookie), so that a page served by the CMS
can call the endpoint. Such a request acts with the user's full rights, and
does not depend on the connection being on.

What keeps another website from driving the endpoint through a signed-in
user's browser is that the browser login is honoured for the CMS's own origin
only. A request that carries the `Origin` of another site is served — a
client such as Claude sends its own with every call — but only on a bearer
token, which has to be presented on purpose; its cookies are ignored.

The metadata, registration and token endpoints carry no cookie and may be read
from any origin.

## Authorization

**Every call runs as the user.** The tools open the JCR session, and run the
GraphQL schema, with the caller's own credentials; none of them opens a
privileged session. The repository's access control is therefore the authority
on what an MCP client can see and change, exactly as it is for Webtop.

A node the user cannot read is not the same as a node that does not exist:

| | A node the user cannot read | No node |
| --- | --- | --- |
| Listing a folder, searching | left out | — |
| A call that names the path | `Access denied: <path> (…)` | `There is no node at <path>, …` |

The difference is deliberate. A person who asks a client for
`/content/sales` and lacks the permission is told that the permission is
missing, which an administrator can grant, rather than being left with a
failure nobody can explain (creating a folder that is "not there" and yet
cannot be created, say). It follows that someone who names a path can learn
that it exists; its content, its properties and its children stay closed. Do
not put into a name what the name itself must not give away.

The connection is entered into knowingly. A user who turns it on, and allows
changes, has chosen to let a client work as them — the choice one makes in
handing a colleague one's keys — and the server does not second-guess it: it
never confines the user's own client more narrowly than the user. A package
that wants an operation left to a person (publishing a site, say) tells the
client so, in its tool descriptions and its knowledge, and leaves the operation
out of the tools it defines; it does not ask the server to refuse the user's
client what the user may do. A user who would rather not take that on leaves
the connection off, or read-only: the CMS works the same without it.

The connection only narrows that: while it is read-only, the client is confined
to the tools that change nothing, whatever the user's own privileges are. That
is enforced in three places that cannot disagree, because all three derive from
one flag on the tool:

1. `tools/list` does not show a read-only client the tools that write;
2. `tools/call` refuses them anyway — hiding a tool is not access control;
3. the tool's `readOnlyHint` tells the client whether a call needs confirming.

A client lists the tools when it connects. After changes are allowed in
Preferences the calls are accepted at once, but a client that is already
running may have to reconnect before it sees the tools.

## Tools

| Tool | Needs | What it does |
| --- | --- | --- |
| `get_node` | read | Metadata of a file or folder: type, size, MIME type, creation and modification, lock and version state, custom properties, how a file is rendered over the web, and what the user may do with it. |
| `list_children` | read | The children of a folder. Paged. |
| `read_file` | read | The content of a file. Text is paged by character; PDF, Office and other documents come back as their extracted text (through `documentText`, below); PNG, JPEG, GIF and WebP come back as images, scaled down when large; other media is described, not returned. |
| `search` | read | Full-text search, PDF and Office documents included, most relevant first, with the passages where the words occur. |
| `query` | read | A JCR XPath query. |
| `grep_files` | read | The lines matching a regular expression in the text files under a folder, with path and line number. |
| `find_files` | read | The files, folders or both under a folder whose name matches a glob, optionally modified since an instant or by a user, newest first. Paged. |
| `version_history` | read | The versions of a versionable node. Each has a `frozenNodePath` that `read_file` accepts, to read the content as it was. |
| `diff_versions` | read | What changed in a versionable file between two versions, or since one: a unified diff of its text, a document's extracted text included. |
| `explain_web_render` | read | Why a web path is, or is not, served the way it is. See below. |
| `search_logs` | read, administrators | The entries of the server log on one day, on every node of a cluster, filtered by a regular expression, level and time of day. See below. |
| `write_file` | write | Create a file, or replace the content of an existing one. |
| `edit_file` | write | Replace one exact piece of a text file and leave the rest as it is. |
| `create_folder` | write | Create a folder; no change when it exists. |
| `set_properties` | write | Set or delete custom properties, all together or not at all. |
| `move_node` | write | Move, rename, or both. |
| `copy_node` | write | Deep copy. |
| `delete_node` | write | Permanent delete. |
| `graphql_schema` | read | The workspace GraphQL schema part by part: the parts with their root fields, or one part's definitions as written. To read before composing a `graphql` call. |
| `graphql` | read / write | Any operation of the workspace GraphQL schema. Mutations need a connection that allows changes. |

These are the built-in tools. A workspace adds its own by writing `tools.yml`
files next to its GraphQL schema; see *Tools defined by the workspace* below.

Paths are absolute repository paths. A relative path, or one containing `.` or
`..`, is refused rather than guessed at.

Listings (`list_children`, `search`, `query`, `find_files`) are paged one way:
`first` sets the page size, and when `hasNextPage` is true, `endCursor` passed
back as `after` reads the next page. Text is paged by character instead
(`read_file`'s `offset` and `limit`): when `truncated` is true, `nextOffset`
is where to read on. A search that stops at a limit says so in `stoppedBy`.

Whether `read_file` treats a file as text is decided by its content when its
MIME type does not say. MIME types are assigned from file names, and many source
formats (templates, scripts, Markdown) map to types that reveal nothing about
being text.

### Images and documents

An image is handed to the model as an image block. A model sees at most
about 1568 px along the longer edge whatever it is given, so a larger image
is scaled down here before it is sent — decoded with subsampling, so a huge
photo never fills the heap — and encoded as JPEG, or PNG when it has
transparency; the result reports the original and the returned sizes, and
the file is not touched. A small image that already fits goes out as it is,
bytes unchanged (an animated GIF stays animated). An image this JVM cannot
decode (WebP, an unusual JPEG) is passed through unchanged up to 5 MB, the
model API's own limit, and described beyond that.

A document — PDF, Word, Excel, PowerPoint, OpenDocument, RTF, EPUB, e-mail —
is never read raw, even when its bytes happen to look like text: `read_file`
runs the `documentText` query (below) and returns the text it extracts, paged
by character like a text file, with title, author and page count when the
document records them. Binary content of no known type goes the same way, so
the extractor can find what text it has.

### Text, documents and media

Whether a file is text, a document or media is decided in one place,
`FileKind`, for every tool that reads, searches, edits or compares, so a file
one tool treats as text is text to all of them. The MIME type decides when it
says something:

| Kind | MIME types | Read | Searched by `grep_files`, edited, compared |
| --- | --- | --- | --- |
| Text | `text/*` (but RTF), `*+json`, `*+xml`, JSON, XML, JavaScript, YAML, GraphQL, SQL, shell, Groovy, TOML, SVG | as it is, in its encoding | yes |
| Document | PDF, `application/vnd.*`, Word, RTF, EPUB, e-mail | extracted text | no |
| Media | `image/*` (but SVG), `audio/*`, `video/*`, `font/*` | images as images; otherwise described | no |
| Unknown | anything else | by its content: text when the first 4 KB hold no NUL byte and decode as UTF-8 (or the file records an encoding); otherwise extracted text | only when it is text |

MIME types are assigned from file names, and many source formats (templates,
scripts, Markdown) map to types that reveal nothing about being text; for
those the content is the witness. A PDF is a document even when its first
bytes look like ASCII: `grep_files` skips it and `edit_file` refuses it,
since changing its bytes as text would corrupt it.

### Documents, edits, diffs, grep and find

Four of the tools above wrap one operation each of the platform's files schema
(`files-schema.graphqls`), and `read_file` reads a document through a fifth,
so what the tool does is also available to Webtop and to the `graphql` tool.
They are part of the server, not of a workspace: every installation has the
same ones, and their names are reserved like those of the other built-in
tools.

| Tool | Operation |
| --- | --- |
| `read_file` (a document) | `Query.documentText` |
| `edit_file` | `Mutation.editFile` |
| `diff_versions` | `Query.fileDiff` |
| `grep_files` | `Query.grepFiles` |
| `find_files` | `Query.findFiles` |

**A document's text** (`read_file`, `documentText`). The extractor is the one
the search index uses, so what `search` finds in a document, `read_file`
shows. Extraction stops at
`offset + limit` characters: a page deep in a long document costs a parse up
to that point, and no more than the page is held in memory. A text file is
read directly, in its encoding; an image, audio or video file is refused
(images come back from `read_file`); an encrypted document is reported as
such; a document without text (a scanned PDF) comes back with an empty
`text` and a `note` saying so.

**`edit_file`** is how a model changes part of a file without rewriting it.
`oldText` has to match the file exactly, whitespace and indentation included,
and exactly once: a text that matches nowhere, or in several places, changes
nothing and the refusal says which, so the client reads the file and tries
again with more context — or sets `replaceAll` to change every occurrence.
Line endings are matched to the file's: an `oldText` with LF finds its text in
a CRLF file and the replacement is written with CRLF. An empty `newText`
deletes the matched text. The file keeps its encoding and MIME type, and the
repository's rules apply as they do to `write_file`: a locked or checked-in
file is refused. Only a text file is edited: a document, media or other
binary content is refused and nothing is written, since the text a model sees
of a PDF is extracted, not its bytes. The result names the line the first
replacement starts on. The server instructions tell a client that may write
to prefer it over `write_file` for a partial change.

**`diff_versions`** compares two versions of a versionable file (`from`,
`to`, names from `version_history`), or a version with the current content
when `to` is omitted; without `from` it starts from the base version, so the
path alone answers "what changed since the last check-in". A PDF, Word,
Excel, PowerPoint or other document is compared by its extracted text (the
first 1,000,000 characters a side, as much as the search index reads, within
30 s for both), so what changed in a contract or a deck reads as changed
lines; `extracted` says so, and a `note` says when a side was cut short.
Lines are compared
with CRLF normalised to LF. The edit script is Myers' algorithm, as in git;
for two texts that differ very widely it falls back to one hunk covering
everything between the common head and tail, so memory stays bounded. `limit`
cuts the diff text on a hunk boundary; `hunks` and `totalHunks` say how much
was left out.

**`grep_files`** is what `search` is not: an exact expression (a Java regular
expression, or literal text with `regex` false), every text file under a
folder, the line it is on. Files are found with an XPath query and read one
at a time; a file that is not text (a document, media or other binary
content), or larger than `maxFileSize` (4 MB by default), is skipped and
counted, never read into memory. `namePattern`
restricts the file names (a glob, case-insensitive); `maxMatches` (200 by
default) stops the search, and `truncated` says it did.

**`find_files`** matches a glob (`*` any run, `?` one character,
case-insensitive) against names. Files come from an XPath query, which the
search index answers without walking the tree; folders are not in the index,
so a search for folders, or for both, walks the tree depth first and stops as
soon as the page is full. For an exact name, `query` with
`element(name, nt:file)` is the one-step answer.

It is also how a client answers "what changed recently": `modifiedSince` (an
ISO-8601 instant) keeps what was modified since then, `modifiedBy` what one
user modified last, and `orderBy: "modified"` puts the newest first — every
match within the scan limit is collected and sorted, then paged. A folder's
modification is its creation.

**`get_node`** includes `permissions`: what the signed-in user may do with the
node — `write` (its content and properties), `addChildren`, `remove`, `lock`,
`manageVersions`, `readAccessControl`, `modifyAccessControl` — as the
repository's access control answers for the user's principals. Access control
is the only limit on what a client can do, and this lets it tell the user
"you cannot change this" before trying. Locks and the check-in state are not
part of the answer; `isLocked` and `isCheckedOut` say those.

### `search` shows where

A search result says which file mentions the words, and its `excerpts` say
where: up to three passages, each with the character `offset` of the word —
pass it to `read_file` as `offset` to read from there —
and, in a text file, the `line`. The search index keeps no text to highlight
from, so the passages are found in the file's own text, read as it is or
extracted as `read_file` extracts it: the first 200,000 characters of
each result, within 10 s for the whole page. A result whose passages lie
further in, or could not be found in time, has none, and is still listed.
The words are the search text's terms (a quoted phrase as one), without the
excluded (`-term`) ones, matched regardless of case. `excerpts: false` leaves
them out; GraphQL computes them only when `excerpts` is selected.

### A change made since you read the file is not overwritten

An MCP client works as its user, next to the user and everyone else in the
workspace. Between reading a file and writing it back, a person may have
saved it in Webtop. `read_file` (and `documentText`) return the file's
`modified`; passed back as `ifModified` to `write_file` or `edit_file`, it
makes the write conditional: when the file has been written since, nothing
is written and the refusal says when and by whom, so the client reads it
again and redoes its change on what is there now.

```
/content/docs/index.md has changed since it was read: it was last modified
2026-10-16T14:21:07.112Z by alice, not 2026-10-16T14:02:31.540Z. Nothing was
written. Read it again and make the change on what it holds now.
```

Every content write advances `jcr:content/jcr:lastModified`, so the instant
is enough to tell; it is compared to the millisecond, whatever its notation.
A file that no longer exists is refused too. The server instructions ask a
client to pass it.

### Limits

Every tool is bounded in what it returns, what it reads and how long it
runs. A request thread cannot be stopped from outside, so work that reaches a
limit ends with what it has, and the result says which limit it was; an
argument above a limit is lowered to it.

| | Limit |
| --- | --- |
| Any tool call | 1,000,000 characters of text (JSON included) in the result; images are not counted. A larger result is not sent: the call fails with a message asking for less. This bounds `graphql` and the workspace's own tools, whose results are as large as the query asks. |
| `read_file` | 500,000 characters a page. Extracting a document's text may take 30 s a call: a document that takes longer is returned as far as extraction got, with a `note` and no `nextOffset`, since every call parses from the start. |
| `edit_file` | A text file of at most 4 MB; a larger one is replaced as a whole with `write_file`. |
| `diff_versions` | Content of at most 4 MB on either side; 500,000 characters of diff. |
| `grep_files` | 1,000 matches, files of at most 16 MB, 10,000 files looked at, 20 s. `stoppedBy` says which limit ended the search (`maxMatches`, `scanLimit`, `timeLimit`). A regular expression that backtracks past the time limit on one line is abandoned rather than allowed to hold the request. |
| `find_files` | 500 nodes a page, 50,000 nodes looked at, 20 s; `stoppedBy` as above. A page that filled up has a next page (`hasNextPage`); a search stopped by a limit does not, because the next page would look at the same nodes again — narrow the folder or the pattern instead. |
| Listings, `search`, `query` | 200 (`list_children`, `query`) or 100 (`search`) results a page. |
| A request | 16 MB (`413` beyond). |

The time limits are checked as the work proceeds: between files, between
lines, and while a document's text is emitted. Work that emits nothing for a
long time — a parser loading a very large PDF before its first page of text —
runs until it emits.

### `write_file` does not replace by accident

`write_file` refuses a path where a file already exists unless `overwrite` is
`true`, and the refusal says what is there:

```
A file already exists at /content/WEB-INF/web.yml (533 bytes, last modified
2026-10-01T06:05:45.588Z by admin). Nothing was written. If it should be
replaced, read it with read_file first, then call write_file again with
overwrite set to true.
```

The whole content is replaced, not merged. A model asked to "add a setting" to
a configuration file otherwise tends to write the file it imagines rather than
the file that exists, and a configuration file that has lost its other keys
fails much later, somewhere else. The server instructions repeat the rule, and
a successful overwrite reports the size, time and author of what it replaced.

Text is written in the encoding the existing file records (UTF-8 for a new
file). The MIME type of a new file is derived from its name by the repository's
type detector; an existing file keeps its type unless one is given.

A checked-in versionable file, or a file locked by someone else, is refused as
it would be for any other client, and the refusal names the lock's owner. A
file is always locked deep, so the repository refuses the write to its
content; a file locked shallow before that rule is checked on the file node
itself (see `documents/resource-locks.md`).

### `graphql_schema` and `graphql` — everything else

The dedicated tools cover content. Everything else the platform exposes —
access control, locks, check-in and check-out, processes and tasks (BPM),
integration routes (EIP), users and groups, and the schema a workspace defines
for its own applications — is already reachable through GraphQL, with
authorization enforced by the resolvers. Rather than mirror each field as a
tool, the server hands the client the schema itself.

Not by introspection, though, or not first. The schema is compiled as one
unit but written in parts — the platform's contributors (`platform` for
content, then `bpm`, `eip`, `idp`, `security`, `workspace`, `files`, `cloud`,
`connections`, `mcp`, `graphql`) and each folder of the workspace's own files
under `/etc/graphql` or `/content/WEB-INF/graphql`, named by the folder
(`site`, `webtop/reversi`) — and each part is small enough to read whole: a
few thousand characters of SDL, with the comments its authors wrote.
`graphql_schema` without arguments lists the parts, one line on each and the
names of its query and mutation root fields, the functions a call names; with
`domain` it returns that part as written. A whole-schema introspection is
several times larger and carries no comments. The one-line description of a
workspace part is the first comment line of its first schema file, so a
package starts its schema with one.

Every mutation run through `graphql` is logged with the user, the workspace
and the root fields it called.

The read-only limit still holds. A read-only client may only run an operation that is
*provably* a query: a mutation, a subscription, or a document whose operation
cannot be determined (unparseable, or several operations and no
`operationName`) is refused before execution. This is as strong as the schema's
own convention that queries do not change state; application-defined resolvers
are trusted to follow it.

Subscriptions are refused for every client: a tool call returns once, and the
server holds no stream open.

### `query` is XPath

The repository's query language is JCR XPath; JCR-SQL2 is not supported.

```
/jcr:root/content//element(*, nt:file)                                  every file under /content
/jcr:root/content//element(.web.yml, nt:file)                           by name: every folder descriptor
/jcr:root/content//element(*, nt:file)[@web.template = "article"]       by property
/jcr:root/content//element(*, nt:file)[jcr:like(@jcr:mimeType, "image/%")]
/jcr:root/content//element(*, nt:file)[jcr:contains(., "invoice")]      full text
```

## Tools defined by the workspace

The built-in tools are general. A workspace that has an application schema
usually has a few operations a client runs again and again, and a generic
`graphql` call for each of them costs the client an introspection, a document
it has to compose, and a chance to get it wrong. A workspace therefore defines
tools of its own, as content: a `tools.yml` file anywhere under `/etc/graphql`
(or `/content/WEB-INF/graphql`), next to the schema it belongs to. The file is
deployed when it is written, like the schema beside it; nothing is built,
restarted or configured.

```yaml
# /etc/graphql/webtop/reversi/tools.yml
tools:
  reversi_room:
    title: Reversi room
    description: One Reversi room of the caller, by id, with its moves so far.
    input:
      properties:
        id:
          type: string
          description: The room id, from reversi_rooms.
      required: [id]
    graphql: |
      query ($id: ID!) {
        reversiRoom(id: $id) { id size status yourSide moves winner }
      }

  reversi_board:
    title: Reversi board
    description: The board of a room as text, with the legal moves of the player to move.
    access: read
    input:
      properties:
        id: { type: string }
      required: [id]
    script: tools/reversiBoard.groovy
```

A tool is one of two things:

- **A GraphQL operation** (`graphql`). The tool's arguments are the operation's
  variables, by name, and the result is the operation's `data`. A query is a
  read tool, a mutation a write tool; the kind is read off the document when
  the file is deployed, so a mutation cannot be passed off as `access: read`,
  and a document whose operation cannot be told (several operations and no
  `operationName`) is refused. The document is validated against the
  workspace schema when the file is deployed, so a field that does not exist
  is reported as a problem of the file rather than failing at the first
  call. `graphql` is either the document or a map with `query` and
  `operationName`.
- **A script** (`script`), a path relative to the file or absolute, run the
  way a GraphQL resolver is: as the caller, compiled once, with the platform
  APIs a resolver has (`log`, `ScriptAPI`, `ProcessAPI`, `IntegrationAPI`, …)
  and three bindings of its own: `args`, the arguments as a map; `graphql`,
  the workspace schema (`graphql.data(document, variables)` returns the
  `data`, `graphql.execute(...)` the whole response); and `mcp`, who is
  calling and whether the connection may write. What the script returns is
  the result: a string as text, anything else as JSON. To hand the model an
  image, the script returns `mcp.image(bytes, 'image/png')` (or a Base64
  string in place of the bytes); the result it gets back takes further
  blocks with `addText`, `addJson` and `addImage`, and `mcp.result(value)`
  starts one from JSON instead. A script is assumed to change content unless
  its `access` says `read`.

The keys of a tool:

| Key | |
| --- | --- |
| `title` | Shown to the user. Defaults to the name. |
| `description` | Required: it is what the model decides by. A string, or a list of lines. |
| `input` | `properties` (name → JSON Schema, each with a `type`) and `required`. No `input` means no arguments. The schema is closed: an argument that is not declared is refused. The server checks this for every tool, the built-in ones included, whatever the client does with the schema; the call answers the tool error `The tool <name> has no argument '<argument>'.` followed by the declared names. |
| `access` | `read`, `write` or `destructive`. Decides whether a read-only connection is shown the tool and may call it, and what the client is told (`readOnlyHint`, `destructiveHint`). |
| `idempotent` | Calling it again with the same arguments changes nothing more. |
| `enabled` | `false` keeps the tool out of the listing without deleting it. |
| `graphql` / `script` | Exactly one. |

The name is the key: 1 to 64 letters, digits, `_` or `-`, and not the name of
a built-in tool. `runAs` is not accepted: a tool runs as the caller, always.
The part that needs other rights goes into a GraphQL resolver with `runAs` in
`wiring.yml`, which the tool then calls; that keeps every elevation in the one
file an administrator reviews, and a tool a client wrote cannot grant itself
anything.

### One broken file does not take the others down

Deployment is file by file, and within a file tool by tool. A `tools.yml` that
cannot be parsed keeps the tools of its last good version in service, marked
stale; a tool whose definition is wrong (no description, an unknown `access`,
a script that does not exist, a name another file took first) is left out and
the rest of the file is deployed. A script with a syntax error deploys and
fails when it is called, as a resolver does. Each problem is written to the
log and recorded on the file's deployment, which the GraphQL query
`mcpToolDeployments` lists:

```graphql
{ mcpToolDeployments { path deployedAt stale problems tools { name kind access enabled } } }
```

This is also how a client that has just written a `tools.yml` finds out
whether its tool exists. The server keeps no session and sends no
`listChanged` notification; a client sees the new tool on its next
`tools/list`. A client that writes schema files or resolvers asks
`graphqlSchemaDeployment` in the same way (`documents/graphql.md`, "Seeing
what deployed"): unlike tools, the schema compiles as one unit, so it reports
the whole compile and the file at fault.

### A client can add tools

Nothing about this is reserved for people. A client whose connection may write,
and whose user may write under `/etc/graphql`, writes a `tools.yml` and a script
with `write_file`, and the tool is served a moment later; the server
instructions say so. What keeps that within bounds is what keeps everything
else within bounds: the tool runs as the user who calls it, with that user's
rights and nothing more; a read-only connection is never offered or allowed a
tool that writes, whatever the file claims about a script; and the files live
where only those allowed to change the application can change them. A tool that
should wait for a review is written with `enabled: false` and turned on by
hand.

## `explain_web_render`

Serving is deliberately forgiving (see `documents/cms-content-rendering.md`). A
folder descriptor that cannot be parsed binds nothing instead of failing; a
binding whose template is missing makes the resolver move on to the next
candidate; and the visitor is only ever told 404. That keeps one bad file from
taking a site down. It also means the reason a page disappeared is recorded
nowhere.

This tool walks the same decisions the web resolver makes and reports each one
instead of swallowing it. Give it the repository path that was requested, even
if no node exists there — for a public URL, the path under the site's document
root. A `/bin/cms.cgi/{workspace}/…` path is accepted as it is.

The binding itself is not re-implemented: the tool asks `WebRenders`, the
resolver that serving and the GraphQL `webRender` field share, so its answer
cannot drift from what is served.

### What it reports

| Field | Content |
| --- | --- |
| `resolution.outcome` | `RENDERED_THROUGH_TEMPLATE`, `SERVED_AS_FILE`, `SERVED_AS_SCRIPT`, `WELCOME_FILE` (a folder, served by the welcome file named in `resolution.welcomeFile`), `HIDDEN_SOURCE`, `PROTECTED`, `ACCESS_DENIED` or `NOT_FOUND`. |
| `resolution.source`, `.template`, `.binding` | What is rendered, through which template, and whether the binding came from a `.web.yml` rule or the file's `web.template` property. |
| `resolution.considered` | Every source that exists and was considered, and why each one was rejected: not bound to a template, output not allowed by the binding, template not found (with the template paths tried). |
| `resolution.anonymous` | Whether an anonymous visitor can read the source and the template. |
| `resolution.blockedBy` | Set to `web.yml` when it exists but cannot be used: the resolution is what would be served, and right now nothing is. A `MISSING` or `EMPTY` `web.yml` blocks nothing; the workspace is served with the defaults. |
| `webYml` | `/content/WEB-INF/web.yml`: its status, keys, parsed content (the defaults when it is `MISSING` or `EMPTY`), and who last modified it. |
| `descriptors` | Every `.web.yml` from the folder up to `/content`, nearest first — the order in which rules apply. Each with its status, its rules, and who last modified it. **Descriptors that exist but are broken are listed, not skipped.** |
| `findings` | The conclusions in plain sentences. |

A file's status is `OK`, `MISSING`, `EMPTY`, `MALFORMED` (with the parser's
message, line and column, and the content), `NOT_A_MAPPING`, `NOT_A_FILE` or
`UNREADABLE`.

### Example

A `.web.yml` is overwritten and loses a closing quote. The page it rendered
now answers 404, and nothing is logged.

```json
{
  "requestedPath": "/content/docs/index.html",
  "resolution": {
    "outcome": "NOT_FOUND",
    "considered": [
      { "source": "/content/docs/index.md", "output": ".html", "rejected": "not bound to a template" }
    ]
  },
  "descriptors": [
    {
      "path": "/content/docs/.web.yml",
      "size": 47,
      "modified": "2026-10-01T06:09:16.557Z",
      "modifiedBy": "admin",
      "status": "MALFORMED",
      "error": "ScannerException: while scanning a quoted scalar\n in reader, line 2, column 12: …",
      "content": "render:\n  - match: \"*.md\n    template: article\n"
    }
  ],
  "findings": [
    "The source /content/docs/index.md exists but is not bound to a template: …",
    "/content/docs/.web.yml exists but is MALFORMED (…). When serving, a descriptor that cannot be used is ignored without an error: it binds no file to a template, and files under /content/docs fall back to the next descriptor up, or are not rendered at all. Last modified 2026-10-01T06:09:16.557Z by admin."
  ]
}
```

### What it does not see

- **Request filters.** The filters configured in `web.yml` are scripts. They run
  before the path is resolved and can change or block a request; the tool
  reports that they are present, and does not evaluate them.
- **Routing in front of the CMS.** How a public URL maps to a repository path
  (reverse proxy, document root) is outside the repository.
- **What the template does.** A template that resolves and then fails while
  rendering is a `RENDERED_THROUGH_TEMPLATE` here and a 500 for the visitor.

The tool reads as the caller. A descriptor the caller may not read is reported
as it appears to them.

## `search_logs`

Reads the server log: the file the log writer keeps per day,
`ROOT.yyyy-MM-dd.log` under `org.mintjams.log.rootdir`. No other file can be
named. It is meant for the questions that used to need someone to copy lines
off the server — did this error happen again, is this message still being
written, what was logged around 14:30.

| Argument | |
| --- | --- |
| `date` | The day, `YYYY-MM-DD` in the server's time zone. Default: today. |
| `pattern` | A Java regular expression an entry must contain. It is matched against the whole entry, stack trace included; `(?i)` ignores case. |
| `level` | The lowest level returned: `SEVERE`, `WARNING`, `INFO`, `FINE`, or `ALL` (the default). |
| `since`, `until` | A time range within the day, `HH:mm` or `HH:mm:ss`; `since` is inclusive, `until` exclusive. |
| `node` | One cluster node, by node id or host name. Default: every node. |
| `limit` | The most recent matching entries returned per node (default 50, at most 200). |
| `before` | Only entries that start before this line; see paging below. |

An entry is what the log writer wrote for one log call: the line with the time
and the source, the line starting with the level, and any lines after it (a
stack trace). Each comes back with its line number, time, level (the
`java.util.logging` name, whatever language the file is written in) and text,
cut at 4,000 characters. `matches` counts every matching entry, not only those
returned, so a search from a given time that finds 0 confirms that a message is
no longer written. `lastEntryAt` is the time of the newest entry in the file,
to tell a quiet log from a stopped one. The result also has the server's `now`
and `timeZone`: times in the log are the server's local time.

### Administrators only

The log is not repository content, so the repository's access control says
nothing about it, and it holds what no single user may see in full: other
users' ids, addresses, and the errors of every workspace. Only an
administrator may read it.

The tool is listed to every client nonetheless. The description says that it
is for administrators, and a call by anyone else fails with a message naming
the user and saying that an administrator can read the logs — so the model can
give the user that answer, instead of concluding that the server has no logs.
Hiding the tool would leave the model no way to tell the two apart.

### In a cluster

Each node writes its own file. The node that takes the call reads its own and
asks the other nodes for theirs over the cluster connections (the
`cms.logs.search` request, on the management network), all at once, and lists
the nodes in the result in member order with their node id and host name.

A node is never silently left out. One whose heartbeat is stale is listed as
not running, with the time of its last heartbeat; one that does not answer
within 20 seconds, or runs a version without the request, is listed with that
reason.

Each node's answer travels in one cluster frame, so it is kept to about 40 KB
of entries: a node returns its most recent matching entries up to `limit` or
that size, whichever comes first. When it has more, its `olderBefore` is a line
number; the same call with `before` set to it and `node` set to that node
returns the entries before. `before` without `node` is refused in a cluster,
because a line number belongs to one node's file.

Logs written to standard output (the Docker log) are not read, and neither is
the log of a node that is down.

## Configuration

`<repository>/etc/mcp.yml` is generated with its defaults on first use and
re-read whenever it changes; no restart is needed.

```yaml
enabled: true

serverName:                 # label that tells this server from your others (prod, staging)

token:
    accessTtl: 3600         # seconds; lifetime of an access token (1 hour)
    refreshTtl: 7776000     # seconds; how long a client stays connected before it is approved again (90 days)
    allowWrite: true        # whether connections may change content
    notBefore:              # ISO-8601 instant; connections approved before it are cut off
```

| Key | Effect |
| --- | --- |
| `enabled` | `false` makes the endpoint and the authorization flow answer `404`, and Preferences says MCP is not enabled. |
| `serverName` | Part of the name clients know the server by (see *Server names*). Defaults to the host name. |
| `token.accessTtl` | A client renews its access token by itself, so this does not limit how long it stays connected. |
| `token.refreshTtl` | Counted from the user's approval and not extended by use. |
| `token.allowWrite` | `false` makes every connection read-only, whatever its user chose, from the next call. |
| `token.notBefore` | Set it to the current time to cut off every client of every user in every workspace at once. Clients approved after that instant work; the connections stay on, so users only have to approve their clients again. The instant is UTC (`Z`) unless it carries an offset (`2026-10-01T12:00:00+09:00`); one that lies in the future rejects every client approved until then, with a token that was issued a moment before. |

**A file that cannot be parsed, or holds a value of the wrong shape, disables
the endpoint** rather than falling back to the defaults. The file carries
`token.notBefore`, and serving requests without it would silently re-admit
every client it had cut off. The reason is written to the log.

To stop one user's clients, turn that user's connection off: the user in
Preferences, or an administrator by deleting
`/home/users/<user>/preferences/mcp` in the workspace.

### Clustering

Tokens verify on every node, because every node shares the secret key, and the
connection is read from the repository, which every node shares.

`mcp.yml` lives in the repository's `etc` directory. Where that directory is
not on shared storage, keep the file identical on all nodes: a `notBefore` set
on one node only is not applied by the others.

The approval page keeps its form value in the HTTP session, which the cluster
shares, so the decision may land on any node. Should the session be lost in
between, the node answers that the page had expired; nothing is approved, and
pressing **Allow** again succeeds.
The record of redeemed authorization codes is node-local too: a code replayed
on another node within its one minute is stopped by PKCE, not by that record.

The endpoint's address is taken from the request (`Host`, and the scheme the
servlet sees), and a client compares it with the URL it connected to. Behind a
TLS-terminating proxy the scheme has to reach the CMS (the HTTP service takes
it from `X-Forwarded-Proto`; see *Behind a reverse proxy* in the README), or
the metadata names `http://` and the client refuses it.

### Behind a reverse proxy

A proxy that publishes the endpoint has to get four things right. Each of them
fails at a different step of adding the connector.

- **Port 443.** Claude's desktop app and claude.ai did not connect when a
  custom non-standard port was used — no packet reached the server, and
  the connector reported that the address could not be reached.
  Publish the endpoint on the default HTTPS port. Claude Code, which connects
  from the user's computer, works on any port.
- **The paths.** `/bin/mcp.cgi/`, `/.well-known/oauth-protected-resource/`,
  `/.well-known/oauth-authorization-server/` and
  `/.well-known/openid-configuration/`, plus `/bin/auth.cgi/saml2/login`, where
  a browser that is not signed in is sent from the approval page. Nothing else
  of the CMS has to be published on that port.
- **`Host` and the scheme.** Pass `Host` exactly as the client sent it, port
  included, in both `Host` and `X-Forwarded-Host` (nginx's `$http_host`), and
  set `X-Forwarded-Proto` (*Behind a reverse proxy* in the README); the
  endpoint's address in the metadata is built from them, a default port
  written out (`:443`) left out. With `$host` the port is dropped, and an
  endpoint published on a port other than the default one is named without
  it.
- **The host name of the sign-in.** The login is a cookie of the host the SAML
  service provider answers on (`sp.rootURL` in `saml2.yml`). The approval page
  reads that cookie, so the endpoint has to be published under the same host
  name. The port may differ — a cookie is not bound to one — but under another
  host name, a subdomain included, the browser signs in and is sent back to
  the sign-in page again and again.

For a CMS whose users sign in at `https://cms.example.org:8443`, publishing
the endpoint on port 443 of the same host looks like this in nginx:

```nginx
server {
    listen 443 ssl http2;
    server_name cms.example.org;

    # the forwarding headers, for every location below (a location that sets
    # a header of its own inherits none of these, and has to repeat them)
    proxy_set_header Host $http_host;
    proxy_set_header X-Forwarded-Host $http_host;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Port "";
    proxy_set_header Forwarded "";

    location /bin/mcp.cgi/ {
        proxy_buffering off;
        proxy_pass http://localhost:8080;
    }
    location /.well-known/oauth-protected-resource/bin/mcp.cgi/ {
        proxy_pass http://localhost:8080;
    }
    location /.well-known/oauth-authorization-server/bin/mcp.cgi/ {
        proxy_pass http://localhost:8080;
    }
    location /.well-known/openid-configuration/bin/mcp.cgi/ {
        proxy_pass http://localhost:8080;
    }
    location = /bin/auth.cgi/saml2/login {
        proxy_pass http://localhost:8080;
    }
}
```

The connector is then added with `https://cms.example.org/bin/mcp.cgi/{workspace}`.

## Logging

Turning a connection on or off, approving a client, and every change made
through MCP are logged at `INFO` with the user and the workspace. The
modification metadata the repository records on a node can tell you who
changed it, not that the change came through MCP; the log can.

```
MCP connection turned on: user=admin workspace=web write=false
MCP client authorized: user=admin workspace=web client=Claude redirect=https://claude.ai
MCP write_file: user=admin workspace=web path=/content/docs/.web.yml bytes=47 (replaced)
MCP edit_file: user=admin workspace=web /content/docs/index.md replacements=1
MCP set_properties: user=admin workspace=web /content/docs/index.md [web.template]
MCP delete_node: user=admin workspace=web /content/a
MCP graphql mutation: user=admin workspace=web operation=(anonymous) fields=lockNode
MCP reversi_play: user=admin workspace=web (workspace tool) arguments=[id, move]
MCP connection turned off: user=admin workspace=web
```

A tool the workspace defines is logged by name and the names of its arguments
— not their values, which may be content — when it changes content
(`access` other than `read`) and succeeds. Read-only calls are not logged.

## Errors

A tool that fails reports it inside a successful response, with `isError: true`
and a message written for the model to act on — which argument was wrong, what
exists at the path, what to do instead. JSON-RPC errors are reserved for
requests that are malformed at the protocol level.

| Status | Meaning |
| --- | --- |
| `400` | The body is not JSON, or `MCP-Protocol-Version` names an unsupported revision. |
| `401` | No credentials, or a token that is invalid, expired, issued for another workspace, older than `notBefore`, or whose connection has been turned off. The message says which, and `WWW-Authenticate` names the metadata to authorize with. |
| `404` | The endpoint is disabled, or the workspace is unknown. |
| `405` | Not `POST`. |
| `413`, `415` | The body is too large, or not `application/json`. |
| `503` | The workspace exists but is not online (starting, stopped or failed); `Retry-After` says when to try again. |

The authorization flow reports its errors the way OAuth defines them: as
`error` and `error_description` in a JSON body from `register` and `token`,
and as parameters on the redirect from `authorize`.

## Trying it with curl

The metadata needs no credentials:

```bash
URL=https://cms.example.org/bin/mcp.cgi/web

curl -si -X POST "$URL" -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'      # 401, WWW-Authenticate: Bearer … resource_metadata="…"

curl -s "$URL/.well-known/oauth-protected-resource"
curl -s "$URL/.well-known/oauth-authorization-server"
```

Calling a tool takes an access token, which only the flow issues. A page of the
CMS can call the endpoint with the browser login instead; from the browser's
console, signed in:

```js
await (await fetch('/bin/mcp.cgi/web', {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call',
    params: { name: 'explain_web_render', arguments: { path: '/content/docs/index.html' } } }),
})).json();
```

## Not included

- **Clients that cannot run the authorization flow.** There is no token to
  paste into a client's configuration or a script: a client has to be able to
  open a browser for the user and receive the result.
- **Client ID metadata documents.** A client is known by its dynamic
  registration only; a client id that is a URL is not fetched.
- **Dedicated BPM and EIP tools.** Starting a process, completing a task or
  starting and stopping a route is possible today through `graphql`. Sending a
  message into a route is not: the schema has no mutation for it. A tool that
  resolves "start the approval for this document" into the right definition
  and variables is a workspace's to define, in its `tools.yml`, since the
  definition is the workspace's; the server does not ship one.
- **Server-initiated messages.** No notifications and no subscriptions: a
  client cannot be told that a task was assigned or a process ended; it has to
  ask. A connection that outlives the browser session is what lets it keep
  asking.
- **Resources and prompts.** Content is reached through tools only.
- **Stopping one client.** A connection is turned off as a whole; its other
  clients are approved again afterwards. When a client was last used is not
  recorded.

## Implementation

`bundles/org.mintjams.rt.cms/src/org/mintjams/rt/cms/internal/mcp/`

| Class | Role |
| --- | --- |
| `McpServlet` | The endpoint: transport, origin check, authentication, and the routing of the authorization flow. Registered through `OSGI-INF/org.mintjams.rt.cms.internal.mcp.McpServlet.xml`. |
| `McpServer` | The protocol: JSON-RPC in, JSON-RPC out. Knows nothing about HTTP, authentication or the repository. |
| `McpTool`, `McpToolResult` | A tool's description, argument handling and result. |
| `McpCallContext` | Who is calling, where, and with what limits. The only way a tool reaches the repository — always as the caller. |
| `ContentTools` | The content tools. |
| `FileTools` | `edit_file`, `diff_versions`, `grep_files`, `find_files`: each one operation of the files schema. |
| `WebRenderTools` | `explain_web_render`. |
| `LogTools` | `search_logs`, and the `cms.logs.search` cluster request that answers it on the other nodes. |
| `GraphQLTools` | `graphql_schema` and `graphql`. The parts the former serves are `GraphQLSchemaDomain`s, recorded by `GraphQLSchemaCompiler` as it merges the schema and kept in the `GraphQLSchemaDeployment`. |
| `McpToolCompiler`, `McpToolRegistry` | The tools a workspace defines: reading its `tools.yml` files, file by file, into the registry the server consults next to the built-in tools. Rebuilt by `WorkspaceGraphQLEngineProvider` with the application schema. |
| `GraphQLToolHandler`, `ScriptToolHandler`, `McpScriptGraphQL` | What a workspace-defined tool does when called: the operation, or the script and its `graphql` binding. |
| `McpGraphQL` | The GraphQL the content tools are built from, and the reshaping of its responses into something compact for a model. |
| `McpOAuth` | The authorization flow: metadata, registration, the approval page, the token endpoint. |
| `McpConnections` | A user's connection to a workspace. |
| `McpConnectionHistory` | The record of each change of a connection. |
| `McpAccessToken` | Issuing and verifying access tokens. |
| `McpConfiguration` | `mcp.yml`. |

Every credential of the flow travels in the encrypted envelope of
`org.mintjams.rt.cms.internal.security.auth.SealedTokens`. The envelope is
shared with the other values the server seals (the state of an
account link, a paging cursor) and has no lifetime of
its own: the lifetimes above are the MCP server's alone.

Preferences reads and changes the connection through the workspace's GraphQL
schema (`mcpConnection`, `setMcpConnection`; `mcp-schema.graphqls`, wired by
`PlatformMcpWiringContributor`). Both act on the caller's own connection.

The operations behind the file tools are in `files-schema.graphqls`, wired by
`PlatformFilesWiringContributor`, with the parts they share in
`org.mintjams.rt.cms.internal.files`: `FileKind` (text, document or media),
`DocumentTexts` (a page of text, or of the text Apache Tika extracts) and
`TextDiff` (the unified diff).

The content tools go through the workspace GraphQL schema wherever a field or
mutation already exists. That keeps an MCP client's view of a node identical to
Webtop's, and every rule a mutation enforces is enforced once, in one place.
The JCR API is used directly only where GraphQL has nothing to offer: reading
content, overwriting a file, and the walk `explain_web_render` performs.

To add a built-in tool, build it with `McpTool.named(…)` and return it from one
of the `*Tools.all()` methods. Mark it `write()` or `destructive()` if it
changes the repository: that one flag hides it from read-only clients, refuses
their calls and sets its hints. A tool that belongs to one application, not to
the server, is a `tools.yml` entry instead (see *Tools defined by the
workspace*); the same flag is its `access`.
