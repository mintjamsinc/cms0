# WOPI host

The CMS is a WOPI host: a document editor that implements WOPI can open,
read and save a file of the repository on behalf of the user who opened it.
The editor runs as a [local service](local-services.md); the browser reaches
it through `/bin/proxy.cgi/<service>` and the editor reaches the CMS through
`/bin/wopi.cgi`.

```
POST /bin/wopi.cgi/<workspace>/open                  the browser: start a document session
GET  /bin/wopi.cgi/<workspace>/files/<id>            the editor: CheckFileInfo
POST /bin/wopi.cgi/<workspace>/files/<id>            the editor: LOCK, REFRESH_LOCK, UNLOCK
GET  /bin/wopi.cgi/<workspace>/files/<id>/contents   the editor: GetFile
POST /bin/wopi.cgi/<workspace>/files/<id>/contents   the editor: PutFile
```

## Opening a file

A page of the CMS (an app that opens documents in the editor) asks to open a
file with the user's own login:

```http
POST /bin/wopi.cgi/system/open
Content-Type: application/json

{"path": "/home/users/alice/report.docx", "service": "office", "edit": true}
```

| Field | Meaning |
| --- | --- |
| `path` | the file, in the workspace of the URL |
| `service` | the local service that edits it; default `office` |
| `edit` | ask for an edit session; default `true`. `false` asks for a read-only one |

The request must come from the CMS's own origin (`Origin` names this server)
with a JSON body; anything else is refused (403, 415), so another website
cannot open — and so lock — a user's files through the user's browser. A
guest is answered 401.

The answer:

```json
{
  "url": "https://cms.example.org/bin/proxy.cgi/office/…?WOPISrc=…",
  "accessToken": "miwopi_…",
  "accessTokenTtl": 1795400000000,
  "mode": "edit",
  "reason": null,
  "lockedBy": null,
  "fileName": "report.docx",
  "extension": "docx",
  "versionable": false,
  "checkedOut": false
}
```

`versionable` says whether the file is under version control, `checkedOut`
whether it is then checked out (see *Version control*).

The page posts `access_token` and `access_token_ttl` as a form to `url` in a
frame (never in a URL). `url` is the editor's page for the file's extension,
read from the service's WOPI discovery (`/hosting/discovery`, kept for ten
minutes, or until the node starts the editor again); a file the editor does
not handle is answered 415.

## One writer at a time

A file is written by one session at a time; there is no co-editing.

- An edit session is granted when the user may write the file and nobody
  holds it. The server then takes an **open-scoped JCR lock** on the file,
  owned by the user: the *edit lease*.
- Anyone who opens the file meanwhile — the same user in another window
  included — gets a read-only session. `mode` is `view`, `reason` is
  `locked` and `lockedBy` names the holder (`{id, name, self}`).
- A user who may not write the file gets a read-only session with
  `reason: "readonly"`.
- A file under version control that is checked in gets a read-only session
  with `reason: "checkedIn"`, and no lease is taken (see *Version control*).
  The reasons are looked at in this order: `readonly`, `checkedIn`, `locked`.
- The lease is an ordinary lock, so everything else respects it: the Content
  Browser shows the file locked, and uploads and other writes are refused
  until it is released.

The editor keeps the lease while it has the document open: its `LOCK` and
`REFRESH_LOCK` (every 15 minutes by default) refresh the lock, and its
`UNLOCK` — sent a few seconds after the last window on the document closes,
after the final save — releases it. The lock's timeout is 30 minutes, so a
lease the editor never took up (a window closed before the document loaded)
or an editor that died gives the file back within that time.

## Version control

A save does not create a version: version history is the user's choice, as
in the other editors. What is checked in is a version, and is not written.

- **A file that is checked in opens read-only** (`reason: "checkedIn"`),
  whoever asks. Checking it out is a step the user takes before the file is
  opened: the host never checks a file out.
- **The opening says where the file stands**: `versionable` and `checkedOut`,
  so that the page can ask about the version, before and after.
- **A save that arrives after the file was checked in is refused** (409,
  `X-WOPI-LockFailureReason: The file is checked in.`). The lease's owner can
  check the file in from elsewhere while the editor has it open — a lock's
  owner writes through it — and what the editor saves after that is not
  written: the version stands. `CheckFileInfo` says `UserCanWrite: false`
  from then on.

The page that opens documents should ask, as the user's own steps (GraphQL
`checkout`, `checkin`, `uncheckout`):

| When | Asked |
| --- | --- |
| before a file that is checked in is opened, when the user may check it out and nobody holds it | *Check out and edit*, *Open read-only*, or *Cancel* |
| the window is closed, the file is still checked out, and something was saved | whether to check it in |
| the window is closed, nothing was saved, and the checkout was made by the question above | whether to undo the checkout |

The second and third are asked once the editor has given the file back: the
page takes the editor's page away, the editor saves what is unsaved and
releases the lease — within a second or so — and only then should the file be
checked in: what the editor saves after a check-in is refused (above). A file
left checked out is checked in from the Content Browser.

## As many documents as fit

An editor the CMS runs itself keeps each open document in a process of its
own, and the node knows how many fit its memory
([local-services.md](local-services.md#memory)). Before a file is opened —
for editing or read-only, before any lease is taken — the node asks for
room. When there is none, the opening is answered

```http
HTTP/1.1 503 Service Unavailable
Content-Type: application/json

{"reason": "busy"}
```

and the page should tell the user that as many documents are open as the
editor can hold. Nothing is queued: the file opens once a document has been
closed. An opening that is admitted counts at once, so several that arrive
together are not all let in on the same room.

An editor the CMS only relays to (declared without `process`), or one that
declares no workers, is not limited.

## The editor's calls

The editor carries no CMS login, only the access token (`access_token` query
parameter). The token is sealed with the installation key and stored nowhere;
it names the user's sign-in identity, the workspace, the file, the mode, the
edit lease and the page's origin, and is valid for ten hours unless
`wopi.yml` says otherwise (see *Configuration*). A token that is not one, has
expired, or names another file or workspace is answered 401. A valid token
is not enough either: the call must be the editor's own (see *Only the
editor*).

Each call is served under a session opened with the user's sign-in identity,
so the user's current rights apply: a right taken away is taken away at once.

| Call | Behaviour |
| --- | --- |
| CheckFileInfo | `UserCanWrite` only while the token's lease is the file's lock, the file is not checked in and the user may write; `PostMessageOrigin` is the page's origin; Save As and Rename are not offered |
| GetFile | the content as stored |
| PutFile | refused unless the token is an edit token (401) whose lease is still the file's lock and the file is not checked in (409, `X-WOPI-LockFailureReason`). When the editor's `X-COOL-WOPI-Timestamp` differs from the file's last modification, answered 409 with `{"COOLStatusCode": 1010}` instead of overwriting. The content is written as the user (`jcr:lastModifiedBy`) |
| LOCK, REFRESH_LOCK | refresh the lease; 409 when it has ended |
| UNLOCK | releases the lease; 200 also when there is none left; 409 when another session holds the lock |

A save does not create a version (see *Version control*).

## Only the editor

The access token is all a call needs to name a user and a file, it passes
through the user's browser on its way to the editor, and `/bin/wopi.cgi`
answers wherever the CMS does. So the editor **signs its calls**, and the CMS
answers the calls above to the editor alone.

- The editor has a key pair, the *proof key*. Its discovery publishes the
  public half (`<proof-key modulus="…" exponent="…" oldmodulus="…"
  oldexponent="…"/>`), which the CMS reads over the loopback address together
  with the rest of the discovery.
- Every call carries `X-WOPI-Proof` — the access token, the URL called and
  the time, signed with RSA and SHA-256 — and `X-WOPI-TimeStamp`.
- A call with a valid token is answered only when the signature verifies for
  the URL the editor was given (`callbackUrl`, or the loopback address, with
  the path and query of the request) and the time is within 20 minutes of the
  server's clock. Anything else is answered **403** and logged
  (`WOPI call refused: not signed by the editor`). A token that is not valid
  is answered 401 as before, whatever the signature.

A token that got into other hands therefore opens nothing on its own: it
reads and writes the file only through the editor, which takes requests from
signed-in users of the CMS only ([local-services.md](local-services.md)).

**Replacing the key.** The discovery names the key before the current one
too, and a call is accepted when the current key verifies `X-WOPI-Proof` or
`X-WOPI-ProofOld`, or the old key verifies `X-WOPI-Proof`. When a call is
signed but does not verify, the CMS reads the discovery again, at most once
in ten seconds, before it refuses: an editor that was given a new key keeps
working without a restart of the CMS.

**An editor without a key** publishes none and does not sign, and **opens no
document**: an opening is answered, before any lease is taken,

```http
HTTP/1.1 503 Service Unavailable
Content-Type: application/json

{"reason": "unsigned"}
```

and the page should tell the user that the editor is not ready and to
contact an administrator. Calls of such an editor are answered 403. The log
names the cause once, when the discovery is read, and each refusal:

```
The discovery of 'office' publishes no proof key: the service does not sign
its calls to the WOPI host. They are refused, and it opens no document,
unless wopi.yml says proof.required: false.

WOPI session refused: user=alice workspace=system path=/home/users/alice/report.docx:
the editor 'office' publishes no proof key, and wopi.yml requires one (proof.required)
```

`proof.required: false` in `wopi.yml` (see *Configuration*) accepts the calls
of an editor without a key on the access token alone, as long as it has
none. An editor that publishes a key is held to it whatever the setting.

Once the editor has a key, documents open from the next time its discovery
is read: at once for an editor the node runs itself, which is started again
to take up the key, and within ten minutes for one that runs elsewhere.

Where the editor keeps its key is the editor's own matter. An editor that
makes its key on its first start needs a place for it that outlives a
restart, writable by the user the CMS runs as and closed to everyone else.

The key is the node's own. Each node's editor calls its own node's WOPI
host, which reads its own editor's discovery, so nothing is shared in a
cluster, and a container that is created anew simply makes a new key.

## In a cluster

Every node runs its own editor and its own WOPI host; nothing is shared
between the editors.

- **Opening works on any node, and so does the lease.** The lease is a JCR
  lock in the shared database, so a user who opens a file on another node
  than its writer's gets it read-only just the same, and the file is free on
  every node once the writer's editor releases it.
- **The editor of a document is the one that received its WebSocket.** The
  page, the WebSocket and the static files may come from different nodes: the
  editor that takes the WebSocket loads the document from its own node's WOPI
  host (`WOPISrc` is always the node's own loopback address), and the access
  token is valid on every node (sealed with the installation key).
- **Each node has room of its own.** How many documents may be open is each
  node's figure, from its own memory, and the node that receives the opening
  answers for itself. Behind a load balancer that keeps a browser on one
  node, that is the node whose editor then holds the document.
- **The editor's other requests reach that same node.** A PDF export, a
  print, *Download as* and an inserted image are plain requests to the editor
  that holds the document; another node's editor would answer 404.
  The editor names the document in the `WOPISrc` query parameter of every
  such request, and its declaration says so (`sessionParameter: WOPISrc`),
  so a node that receives one for a document another node holds passes it to
  that node ([local-services.md](local-services.md#sessions-in-a-cluster)).
  The load balancer needs no sticky routing for the editor.

## Configuration

### The access token's lifetime and the editor's signature

`<repository>/etc/wopi.yml` is optional; without it the defaults apply. It
is re-read whenever it changes; no restart is needed.

```yaml
token:
    ttl: 36000              # seconds; lifetime of a document session's access token (10 hours)
proof:
    required: true          # an editor must sign its calls
```

| Key | Effect |
| --- | --- |
| `token.ttl` | How long a document can stay open: the editor's calls are answered 401 once the token has expired, and the document has to be opened again. Counted from the opening and not extended by use. A change applies to documents opened after it; a session already open keeps the lifetime it was opened with. |
| `proof.required` | Whether an editor must sign its calls (see *Only the editor*); default `true`. With `true`, an editor that publishes no proof key opens no document (503, `{"reason": "unsigned"}`) and its calls are refused (403). With `false`, the calls of such an editor are accepted on the access token alone. An editor that publishes a key is held to it either way. A change applies at once, to documents already open too. |

The lifetime is the document sessions' own. It is independent of the
lifetimes of the MCP server's tokens (`mcp.yml`, see
[mcp-server.md](mcp-server.md)) and of the browser sign-in: each is set in its
own place, and changing one leaves the others as they are.

**A file that cannot be parsed, or holds a value of the wrong shape, stops
documents from being opened** (503) rather than falling back to the default:
a lifetime shortened here would otherwise silently become ten hours. The
reason is written to the log. Sessions already open keep their lifetime;
the editor's calls for them are held to the defaults meanwhile, so a
signature is required of them.

In a cluster, where the repository's `etc` directory is not on shared
storage, keep the file identical on all nodes: a token is valid on every
node for the lifetime the node that opened the document gave it, and each
node goes by its own file for the signature.

### How the editor reaches the CMS

The editor must know how to reach the CMS. By default the `WOPISrc` it is
given is the CMS's own loopback address (`http://127.0.0.1:<port>`). An
editor that is not installed as a package but run by other means (another
container) is declared by the operator ([local-services.md](local-services.md)),
and `callbackUrl` in that declaration names how it reaches the CMS:

```yaml
# /etc/graphql/office/local-services.yml, written by the operator
office:
  url: http://127.0.0.1:9000
  callbackUrl: http://cms:8080
```

and enabled in `/etc/office/local-services.yml` (`office: { enabled: true }`).

The editor must trust that host as its WOPI host, in the editor's own
configuration.

The files must carry their content types; the bundled `mime.types` lists the
OpenDocument and Office types (`odt ods odp docx xlsx pptx`). An installation
whose `etc/mime.types` was placed before they were added needs the lines added
there, and files already stored keep the type they were given.

## Related code

- `org.mintjams.rt.cms.internal.wopi.WopiServlet` — opening, the lease, the editor's calls
- `org.mintjams.rt.cms.internal.wopi.WopiAccessToken` — the token
- `org.mintjams.rt.cms.internal.wopi.WopiConfiguration` — `wopi.yml`
- `org.mintjams.rt.cms.internal.wopi.WopiDiscovery` — the editor's discovery
- `org.mintjams.rt.cms.internal.wopi.WopiProof` — the editor's signature
- `org.mintjams.rt.cms.internal.security.auth.SealedTokens` — the encrypted
  envelope the token travels in, shared with the other values the server
  seals
