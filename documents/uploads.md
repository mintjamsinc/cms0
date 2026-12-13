# Uploads

A browser sends a file's bytes to the CMS in chunks: it *stages* them, then
says what to do with the whole. Every path that saves bytes from the browser
goes through this staging — a file from the PC, an editor saving a
repository file, a save drag, a binary property, a file sent on to a drive —
so no request carries a whole file, and a reverse proxy can keep its default
body limit (nginx: 1 MB).

## The calls

All four are GraphQL mutations of the platform schema, run as the caller.

```graphql
initiateMultipartUpload: MultipartUploadInfo!          # { uploadId, totalSize, chunkSize }
appendMultipartUploadChunk(input: { uploadId, data, offset }): MultipartUploadInfo!
completeMultipartUpload(input: { uploadId, path, name, mimeType, overwrite, totalSize }): Node!
abortMultipartUpload(input: { uploadId }): Boolean!
```

1. **`initiateMultipartUpload`** opens an upload and answers its `uploadId`
   and `chunkSize`, the most bytes one append may carry (512 KiB). A chunk of
   512 KiB is about 683 KiB as base64 in a GraphQL request.
2. **`appendMultipartUploadChunk`** writes `data` (base64, at most
   `chunkSize` bytes decoded) at `offset`. Chunks may arrive in any order and
   at the same time; sending the same `offset` again replaces that chunk, so
   a chunk whose answer was lost is simply sent again. Without `offset` the
   chunk goes after the last one (the form older senders use). The answer's
   `totalSize` is the bytes held from offset 0 without a gap.
3. Then the whole is used, once:
   - **`completeMultipartUpload`** writes it as the content of a new file (or
     of the existing file, with `overwrite`).
   - **`setProperties`** with `binaryUploadId`, `binaryArrayUploadIds` or
     `binaryArrayItems` writes it as a binary property.
   - **`startExportCloudUpload`** sends it to a drive as a background job
     ([webtop-cloud-storage.md](webtop-cloud-storage.md)).
   - **`writeCloudUpload`** writes it over a file of a drive, on the
     condition that the file has not changed since the caller read it
     ([webtop-cloud-storage.md](webtop-cloud-storage.md#opening-a-cloud-file-in-an-app)).

   With `totalSize` (`completeMultipartUpload`), the upload must hold exactly
   that many bytes from offset 0; without it, the whole is what the chunks
   cover. A gap is refused with `UPLOAD_INCOMPLETE`, naming the first missing
   offset; the upload stays, so that chunk can be sent and the call made
   again. Once used, the upload is gone.
4. **`abortMultipartUpload`** discards an upload that is not wanted any more.

An upload belongs to the user who opened it, in the workspace it was opened
in. For anyone else, it does not exist. Only a signed-in user opens one: a
guest's `initiateMultipartUpload` is refused with `FORBIDDEN`. Guests are all
one and the same user, so their uploads would share one owner and one limit.
A page that takes files from people who are not signed in receives them
through an endpoint of its own, with limits of its own.

## How the Webtop sends

The Webtop's content service sends every file this way;
`appendMultipartUploadData(uploadId, blob | string, { onProgress, isCanceled })`
is the one call its apps make between `initiateMultipartUpload` and the use
of the upload.

- It cuts the data into chunks of the `chunkSize` that `initiateMultipartUpload`
  answered, and sends each with its `offset`.
- Up to **three chunks of one file** are on their way at a time. The order
  they arrive in does not matter, and a round trip no longer waits for the
  one before it.
- A chunk that got no answer — a network failure, or `502`/`503`/`504` from
  a proxy — or that was answered `UPLOAD_BUSY` is sent again at the same
  offset, after 0.5, 1 and 2 seconds; three times at most. Any other refusal
  ends the sending at once and rejects with the server's error, whose `code`
  is one of the table below.
- A second call for the same upload continues where the first one ended;
  `completeMultipartUpload` then passes the size of the whole as
  `totalSize`, so a chunk that went missing is refused rather than saved as
  a shorter file.
- `isCanceled` is asked before each chunk; a cancel lets the chunks on their
  way finish and resolves `false`, and the caller aborts the upload.

A sender of its own (a script, another client) needs none of this: chunks
appended without `offset`, one after another, still work, also in a cluster.
Such a sender must not send a chunk again when no answer came, since it
cannot tell whether it was added.

## From a script

A script reads an upload with `UploadAPI`: a Groovy resolver of the
workspace's GraphQL schema, say, that a browser calls with the `uploadId`
once its chunks are sent.

```groovy
def up = UploadAPI.get(args.uploadId);       // the caller's upload, else UPLOAD_NOT_FOUND
if (up.size > 10L * 1024 * 1024) {           // UPLOAD_INCOMPLETE when the chunks leave a gap
	throw new IllegalArgumentException('The file is too large.');
}
def session = context.session;
try {
	def file = session.getResource('/var/myapp/files').createFile(args.name);
	file.write(up);                           // or file.setProperty('myapp:data', up)
	file.setContentType(args.mimeType);
	session.commit();
} catch (Throwable ex) {
	session.rollback();
	throw ex;
}
up.remove();
```

| `UploadAPI` | |
| --- | --- |
| `get(uploadId)` | The upload of the context's user, in the context's workspace. Another user's upload, one that is gone and an id that names none are all `UPLOAD_NOT_FOUND`, and so is every id in a guest, anonymous, system or service context |
| `chunkSize` | The most bytes one chunk may carry (512 KiB) |

| `Upload` | |
| --- | --- |
| `id` | The `uploadId` |
| `size` | The bytes of the whole upload; `UPLOAD_INCOMPLETE`, with the first missing `offset`, when the chunks leave a gap |
| `inputStream` | The whole upload, checked to have no gap; the caller closes it. `Resource.write(up)` and `Resource.setProperty(name, up)` read it this way |
| `remove()` | Discards the upload; `false` when there was none |

- **Reading does not use it up.** The script saves what it read, then
  calls `remove()`. Unlike the GraphQL uses above, a failure to save leaves
  the upload as it was, so the script can try again. An upload that is never
  removed is swept 24 hours after it was last touched, and counts against
  the node's `maxStagingSize` until then.
- **The owner is checked once, by `get`.** The `Upload` keeps its owner, so
  it can still be read after the script has moved to another context, for
  instance to write as a service user
  (`ScriptAPI.createServiceUserContext`). `get` itself refuses in a service
  context: take the upload first, then switch.
- **Name and type are the caller's.** An upload holds bytes only. The file
  name, the media type and any limit smaller than the server's (size, kinds
  of file) are the script's to take from its arguments and check.
- **In a cluster nothing changes.** An upload another node holds is read
  from that node as the stream is read, and `remove()` is passed to it.

A failure while the upload is being read — written to a file or a property,
here or by `completeMultipartUpload` — fails the write: nothing is saved.
The GraphQL answer carries the upload's own code (`UPLOAD_INCOMPLETE`,
`UPLOAD_BUSY`, `UPLOAD_OWNER_STOPPED`, ...) even though the failure arose
inside the repository, so a client acts on it as the table below says.

## Errors

A refusal is a GraphQL error whose `extensions.code` says what happened:

| `extensions.code` | When | What the sender does |
| --- | --- | --- |
| `UPLOAD_NOT_FOUND` | No such upload for this user: never opened, already used or aborted, expired, or its server started again | Gives up; the file is uploaded again from the start |
| `UPLOAD_CHUNK_TOO_LARGE` | A chunk over `chunkSize` (`extensions.chunkSize`) | Gives up (the sender is wrong) |
| `UPLOAD_TOO_LARGE` | `offset` + length over the largest file the server takes (`extensions.limit`) | Gives up and says how large a file may be |
| `UPLOAD_STORAGE_FULL` | The server holds as many uploads as it may, or its disk is running low | Gives up and asks to try later |
| `UPLOAD_LIMIT_EXCEEDED` | The user has as many uploads open on that server as one may (`extensions.limit`; from `initiateMultipartUpload`) | Gives up and asks to wait for the others |
| `UPLOAD_BUSY` | The server holding the upload could not be reached this time (cluster) | Sends the same chunk again |
| `UPLOAD_OWNER_STOPPED` | The server holding the upload has stopped (cluster) | Gives up; the file is uploaded again from the start |
| `UPLOAD_INCOMPLETE` | The whole has a gap; `extensions.offset` is the first missing byte | Sends the missing chunk, then completes again |

## Where an upload is staged

The node that answers `initiateMultipartUpload` holds the upload, on its own
disk, under its temporary directory:

```
<node-local>/tmp/uploads/<uploadId>/upload.json          who opened it, in which workspace, when
<node-local>/tmp/uploads/<uploadId>/000000000000000000   the chunk at offset 0
<node-local>/tmp/uploads/<uploadId>/000000000000524288   the chunk at offset 524288
```

A chunk is written under a temporary name and then renamed, so a
half-written chunk is never read. What the node knows of its uploads is kept
in memory; the temporary directory is wiped when the node starts, and the
uploads with it.

In a cluster, the holder's node id is the first part of the `uploadId`
(`<node id>.<random>`, both base64url), so every node knows from the id where
the upload is. A single server's ids are the random part alone.

## In a cluster

The requests of one upload may reach any node; nothing needs sticky routing.
A request for an upload another node holds is passed to that node over the
cluster's data connections ([clustering.md](clustering.md#data-connections)):

| Request | On the node holding the upload | On another node |
| --- | --- | --- |
| `initiateMultipartUpload` | — | The node that answers holds the upload |
| `appendMultipartUploadChunk` | Written to its disk | Decoded, checked against `chunkSize`, and sent to the holder as bytes; the holder's answer, or its refusal, is the answer. A chunk without `offset` is given a name on the way, so that the holder adds it once when the data connection has to send it again |
| `completeMultipartUpload` | Read from its disk | Read from the holder in ranges of 1 MiB as it is written to the repository; the upload is discarded at the holder once the file is saved |
| A binary property | Read from its disk | Read from the holder the same way; the upload is discarded once it has been read |
| `startExportCloudUpload` | The job reads it from its disk | The job first copies it to its own node's temporary directory and has the holder discard it, then sends it to the drive |
| `writeCloudUpload` | Read from its disk | Read from the holder in ranges of 1 MiB as it is sent to the drive; the upload is discarded at the holder afterwards |
| `abortMultipartUpload` | Discarded | Passed to the holder |

What is written to the repository is written by the node that received the
request, in the user's session.

**When the holder stops, its uploads are lost.** The browser is told
`UPLOAD_OWNER_STOPPED` at once — the node is gone from the heartbeat, or its
connections are down while it cannot be reached — and the user uploads the
file again. A holder that has started again answers `UPLOAD_NOT_FOUND`, its
temporary directory having been wiped. An upload is not taken over by
another node. A completion or a job that was reading from the holder fails
without saving anything.

Before a planned restart of a node, let the uploads in progress finish, or
expect the users to send those files again.

## Limits

Every node counts the uploads it holds, against limits read from the
repository's `etc/upload.yml`. The file is optional and read again when it
changes; give every node the same one.

```yaml
# etc/upload.yml — the defaults
maxFileSize: 2GiB        # the largest file one upload may hold
maxStagingSize: 8GiB     # all uploads one node holds together
minFreeSpace: 10GiB      # leave this much free on the disk of the temporary
                         # directory (default: 10% of that disk or 10 GiB,
                         # whichever is smaller)
maxUploadsPerUser: 16    # uploads one user may have open on one node
```

Sizes are bytes, or a number with `KiB`, `MiB`, `GiB` or `TiB`. A value may
be `${env.NAME}` or `${env.NAME:-default}`. A file that cannot be read is
logged and the defaults apply until it is fixed. The limits in force are
logged whenever the file is read.

| Limit | Refused with |
| --- | --- |
| `maxFileSize` | `UPLOAD_TOO_LARGE`, by the chunk that would go past it |
| `maxStagingSize`, `minFreeSpace` | `UPLOAD_STORAGE_FULL`, by `initiateMultipartUpload` and by a chunk that adds bytes (a chunk sent again only counts what it adds) |
| `maxUploadsPerUser` | `UPLOAD_LIMIT_EXCEEDED`, by `initiateMultipartUpload` |

Since a node counts only its own uploads, a user may have up to
`maxUploadsPerUser` open on each node, and the temporary directory of each
node needs room for `maxStagingSize`. The chunk size is fixed and not a
setting.

## Clean-up

- An upload is removed as soon as it has been used or aborted.
- Every five minutes, each node removes the uploads it holds that nobody has
  touched for 24 hours (a browser closed halfway, say). An upload that is
  being read — a completion or a job in progress — is left alone until the
  reading ends. Each node sweeps only its own, so nothing is coordinated.
- A node's start wipes its temporary directory, uploads included.

## The reverse proxy

Nothing needs opening for uploads: the largest request is one chunk, about
683 KiB. The default body limit of nginx (1 MB) is enough. Office desktop
saves (`/bin/desktop.cgi/`) are the exception: Word and the like send a whole
file in one request, which is not an upload in the sense of this page.
