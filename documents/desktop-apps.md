# Desktop sessions

An app on the user's computer that can be started with an address — "open
the file at this URL" — can read and save a file of the repository on behalf
of the user who asked for it. The CMS gives the address and decides whose
requests they are; what the desktop app's requests mean is answered by a
**handler** that an installed Webtop app brings with it.

```
POST /bin/desktop.cgi/<workspace>/open                   the browser: open a session
GET  /bin/desktop.cgi/<workspace>/sessions               the browser: the user's sessions
POST /bin/desktop.cgi/<workspace>/sessions/<id>/close    the browser: end one
POST /bin/desktop.cgi/<workspace>/sessions/<id>/forget   the browser: list an ended one no more
     /bin/desktop.cgi/<workspace>/s/<token>/…            the desktop app: any method, handed to the handler
```

The platform knows no desktop app. It does what a package cannot do for
itself:

- **It says whose requests they are.** A desktop app carries no sign-in: its
  requests have no cookie, and nothing in them names a user. A session is
  opened by the browser with the user's own login, and every request to the
  session's address is served as that user.
- **It takes an address that ends in a file name.** A desktop app wants the
  name of the file at the end of the address and may ask about the "folder"
  above it. Everything after the token is handed to the handler as it is.

The rest — the scheme the app is started with, the kinds of file, the
answers to its requests, what is locked and when, when the user is done — is
the handler's.

## Declaring a handler

An app names its handlers in `app.yml`, under `extensions.desktop`:

```yaml
# apps/zz-example/app.yml
extensions:
  desktop:
    editor:                                   # the handler zz-example/editor
      title: Example Editor
      handler: example.desktop.EditorHandler
```

A handler is named `<app relPath>/<name>`. Its class is a source of the
workspace (`/usr/local/classes`, shipped in the package's `deploy/`), with
static methods that take the script API of the session's user and the
session:

```groovy
package example.desktop;

class EditorHandler {

	// The session is being opened: answer what the browser needs to start the app.
	static Map open(scriptAPI, session) {
		return [launch: 'example-editor:' + session.url + session.file.name];
	}

	// One request of the desktop app.
	static void service(scriptAPI, session) {
		def response = session.response;
		if (session.request.method == 'GET' && session.path == session.file.name) {
			response.setContentType(session.file.contentType);
			response.outputStream << session.file.contentAsStream;
			session.extend(600);
			return;
		}
		response.sendError(405);
	}

	// Optional: the user ends the session in the Webtop.
	static void close(scriptAPI, session) {
	}

}
```

Only the apps folder of the Webtop (`/usr/share/webtop/apps`) is read for
declarations, so the classes that run are those of the apps an administrator
installed; an `app.yml` kept elsewhere declares nothing. A handler is offered
to whom its app is offered (`roles` in `app.yml`).

### The session

| | |
| --- | --- |
| `file` | The file the session is for, as a resource of the user: read, written and locked with the user's rights. |
| `repository` | The user's session of the repository. A change the handler makes is the handler's to commit. |
| `url` | The address of the session, ending with a slash. It is what the desktop app is given, with whatever the app wants after it. `null` in `close`. |
| `path` | What follows the address in the request, decoded, without a leading slash. Empty for the address itself, and in `open` and `close`. |
| `request`, `response` | The desktop app's request and its answer; `null` in `open` and `close`. |
| `options` | What the opening was given as `options`. |
| `state` | The handler's notes, kept from call to call: maps, lists, strings, numbers and booleans. Nobody else reads them. |
| `info` | What the user's Webtop is told about the session (how far it is, what was saved), kept like the notes. |
| `id`, `handler`, `workspace`, `userId`, `created`, `expires`, `ended` | The session itself. Times are in milliseconds. |
| `extend(seconds)` | The session lasts `seconds` from now — longer or shorter than before, never beyond the longest a session may last. |
| `end(reason)` | The session ends: its address answers nothing from now on. |

`state` and `info` together hold at most 32 KB of JSON.

A handler runs with the user's rights and no others: what the user cannot
read, it cannot read. It is code an administrator installed, trusted as a
GraphQL resolver of a package is.

## Opening

A page of the CMS opens a session with the user's own login:

```http
POST /bin/desktop.cgi/system/open
Content-Type: application/json

{"handler": "zz-example/editor", "path": "/content/reports/2026.txt", "options": {}}
```

| Field | Meaning |
| --- | --- |
| `handler` | the handler, `<app relPath>/<name>` |
| `path` | the file, in the workspace of the URL |
| `options` | optional; handed to the handler |

The request must come from a signed-in user (401 otherwise), from the CMS's
own origin (`Origin` names this server, 403 otherwise) and with a JSON body
(`Content-Type: application/json`, 415 otherwise), so another website cannot
open a session through the user's browser. A body that is not a JSON object,
lacks `handler` or `path`, or has an `options` that is not an object, is
answered 400; one over 16 KB, 413. The file must be one the user can read (404, 403) and a file
(400); the handler must be declared by an installed app that is offered to
the user (404, `{"reason": "handler"}`).

The answer is what the handler's `open` returned, with the session added:

```json
{
  "launch": "example-editor:https://cms.example.org/bin/desktop.cgi/system/s/…/2026.txt",
  "id": "Zq0…",
  "handler": "zz-example/editor",
  "open": true,
  "expires": 1795685155761
}
```

- `id`, `handler`, `open` and `expires` are the platform's, whatever the
  handler answered under those names. `id` names the session for the user's
  Webtop. It opens nothing: the token is in the address the handler built,
  and nowhere else in the answer.
- A handler that calls `end` while opening refuses the session: the answer
  is still 200, with `"open": false` and `reason` set to what the handler
  gave `end`, and nothing is kept of it. For a session that is open the
  platform adds no `reason`: the name is the handler's to use.
- A handler that throws, or whose class cannot be loaded, is answered 500;
  the log says why.

## The desktop app's requests

Whatever is sent to `/bin/desktop.cgi/<workspace>/s/<token>/…` — any method,
any path after the token — is handed to the handler's `service`, under a
session of the repository opened with the sign-in identity of the user who
opened the session. The user's current rights apply: a right taken away is
taken away at once.

- **The address is all that counts.** Cookies and an `Authorization` header
  in the request are not looked at, and change nothing about who it is served
  as. The handler still sees them in `request`.
- **An address that names no open session answers 404** to every method,
  whether the token was never one, the session has ended, its time has
  passed, the file is gone or no longer the user's to read, the user can no
  longer sign in, or the app has been removed.
- A handler that throws is answered 500 and logged. The session goes on as
  it was: what the handler noted on the way to failing is not kept.
- `state`, `info` and the session's time are saved after the call when they
  changed. Two requests answered at the same moment are not merged: the one
  that finishes last is what is kept.

## How long a session lasts

A session lasts 30 minutes from its opening, and from then on as long as its
handler says: `extend(seconds)` sets the time anew at each call. However
often it is extended, it ends ten hours after it was opened. It also ends
when the handler calls `end`, and when the user closes it.

Nothing runs in the background. A session whose time has passed is ended
when it is next looked at — by a request to its address, or when its user's
sessions are listed. Its record is kept for a day after it ended and removed
when another session is opened.

## The user's sessions

```http
GET /bin/desktop.cgi/system/sessions
```

```json
{
  "sessions": [
    {
      "id": "Zq0…",
      "handler": "zz-example/editor",
      "path": "/content/reports/2026.txt",
      "fileId": "c945a4c9-…",
      "open": true,
      "created": 1795683355761,
      "expires": 1795685155761,
      "info": {"saves": 1}
    }
  ]
}
```

The signed-in user's own sessions, oldest first: those open, and those that
ended within the last day (with `ended` and `reason`: the handler's own
reason, `expired`, or `closed`). `path` is where the file was when the
session was opened; `info` is what the handler put there. Neither the token
nor the handler's notes are in the list.

```http
POST /bin/desktop.cgi/system/sessions/<id>/close
```

ends a session of the user's own, from the CMS's own origin. The handler's
`close` is called first, if it has one, so that it can let go of what it
holds for the session; then the session is ended with the reason `closed`,
unless the handler ended it with a reason of its own. The answer is the
session as the list shows it. Closing a session that has already ended
changes nothing.

```http
POST /bin/desktop.cgi/system/sessions/<id>/forget
```

removes a session of the user's own that has ended from the list, from the
CMS's own origin: the user has seen that it ended and has nothing left to do
about it. Without this an ended session stays listed for a day. A session
that is open is not forgotten (409); it is closed first.

When a session is opened, ends or is forgotten, and when a request of the
desktop app made its handler change `info`, its user is sent a topic message
on `desktop/sessions` ([topic-messages.md](topic-messages.md)), with
`{type: "opened" | "ended" | "changed" | "forgotten", id, handler, reason}`.
A message is a hint to read the list again, not a record.

## The records

A session is a file under `/var/desktop/sessions` of its workspace, written
by the platform with a service session. The records are in the repository so
that every node of a cluster answers for a session another node opened, and
so that a session outlives a restart: the desktop app that holds its address
may have unsaved work.

- A record is named by the SHA-256 of the session's token. The token itself
  is stored nowhere: whoever reads a record cannot use the session.
- The user's sign-in identity is in the record sealed with the installation
  key, as in the access token of a document session ([wopi.md](wopi.md)).
- `/var/desktop` is closed to everyone when the platform makes it (the root
  of a workspace lets everyone read): administrators read it, and the
  platform reads it with a service session, which access control does not
  apply to.

## What to know when running it

- **The address is the session's credential.** While the session is open,
  whoever knows the address reads and writes what the handler lets that
  address read and write, as the user. It is a random value of 128 bits,
  handed to the desktop app alone; it ends up wherever that app keeps the
  addresses it opened, and in the access logs of what lies between the app
  and the CMS. It is worth nothing once the session has ended.
- **Sessions are opened over HTTPS only**, so that the address is not sent in
  the clear; an opening over plain HTTP is answered 403 with
  `{"reason": "insecure"}`. A request to the loopback address (`localhost`,
  `127.0.0.1`, `[::1]`) is let through for development. Behind a reverse
  proxy that ends TLS, the proxy passes `Host` exactly as the client sent
  it, port included, in both `Host` and `X-Forwarded-Host` (nginx's
  `$http_host`), and sets `X-Forwarded-Proto` (*Behind a reverse proxy* in
  the README, with an nginx example): that is how the CMS knows the request
  came over HTTPS, and the session's address is built from that scheme and
  `Host`, a default port written out (`:443`) left out. An opening is
  accepted only when its `Origin` is that address, so a proxy that drops the
  port (nginx's `$host`, with the CMS published on a port other than 443) has
  every opening answered 403 `Cross-origin requests are refused.`.
- **A reverse proxy must pass the methods the desktop app uses** to
  `/bin/desktop.cgi`, whatever they are (a handler may answer `LOCK` or
  `PROPFIND`), and a request body as large as the files that are saved.
- **Without an app that declares a handler, nothing can be opened**: the
  endpoint answers, and every opening is refused for want of a handler.

## Configuration

`<repository>/etc/desktop.yml` is optional; without it the defaults apply.
It is re-read whenever it changes; no restart is needed.

```yaml
enabled: true           # false: no session is opened, and those open are answered no more
session:
    ttl: 36000          # seconds; the longest a session lasts (10 hours)
    idle: 1800          # seconds; how long a session lasts until its handler extends it (30 minutes)
https:
    required: true      # sessions are opened over HTTPS only
```

| Key | Effect |
| --- | --- |
| `enabled` | With `false`, every address under `/bin/desktop.cgi` answers 404: no session is opened, and the desktop apps that have one open can no longer read or save through it. |
| `session.ttl` | The longest a session lasts, counted from its opening, however often its handler extends it. A change reaches a session that is open the next time its handler extends it. |
| `session.idle` | How long a new session lasts when its handler does not say. Never more than `session.ttl`. |
| `https.required` | With `false`, sessions are opened over plain HTTP as well. For a closed test network only: the address travels in the clear. |

**A file that cannot be parsed, or holds a value of the wrong shape, stops
sessions from being opened** (503) rather than falling back to the defaults:
a switch turned off here would otherwise silently be on. The reason is
written to the log. Sessions already open go on, held to the defaults.

In a cluster, where the repository's `etc` directory is not on shared
storage, keep the file identical on all nodes: each node goes by its own.

## Related code

- `org.mintjams.rt.cms.internal.desktop.DesktopServlet` — the addresses, who a request is served as, calling the handler
- `org.mintjams.rt.cms.internal.desktop.DesktopHandlers` — the declarations in `app.yml`
- `org.mintjams.rt.cms.internal.desktop.DesktopSession` — what a handler is handed
- `org.mintjams.rt.cms.internal.desktop.DesktopSessions` — the records
- `org.mintjams.rt.cms.internal.desktop.DesktopConfiguration` — `desktop.yml`
