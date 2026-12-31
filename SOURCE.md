# SMB2TV: how it is built

[Polska wersja](SOURCE.PL.md) · [What the app does](README.md)

This is the technical handbook of SMB2TV: the idea, the modules, every file and the reasons behind the less obvious
decisions. Comments in the code are in Polish.

## 1. In short

- One Android app, one screen, one Gradle module (`app`), plain Java 8, **no libraries** (JUnit only in the tests).
- Two servers written from scratch run inside the app process: **SMB2** on port 4450 and **HTTP** on port 8080
  (or the first free one up to 8090). Both
  share the same folder, Download.
- There is no Android service. The servers live as long as the screen is visible.
- The code has two packages with a one-way dependency:

```
pl.smb2tv.tv     screen, permission, Android resources        (needs Android)
      |  uses
      v
pl.smb2tv.core   SMB and web servers, QR code, path safety    (plain Java, no Android classes)
```

Because `core` does not know Android, both servers can be run and tested on an ordinary computer (`DevServer`).

`core` talks back to the app through two small interfaces: `TransferListener` (bytes copied, file changed) and
`WebTexts` (translated texts for the web page).

| Setting | Value |
|---|---|
| Application id, namespace | `pl.smb2tv.tv` |
| `minSdk` / `targetSdk` / `compileSdk` | 21 / 29 / 36 |
| Ports | SMB 4450, web 8080–8090, first free (`MainActivity`) |
| Share name | `Download` |
| Gradle / Android plugin | 8.14.3 / 8.13.2 |

## 2. How it works

### Life of the app

1. `onCreate` keeps the screen on, prepares the Wi-Fi lock and asks for the storage permission if it is missing.
2. `onStart` takes the Wi-Fi lock and starts both servers on a single background thread (`WORKER`), so starting and
   stopping never overlap. The thread is shared by successive openings of the screen, so the previous one frees the
   ports before the next one takes them. The servers start independently: one can work without the other. It also creates the Download folder if needed and checks that it is writable by really
   creating a file, because `File.canWrite()` can be too optimistic on Android.
3. Every second `tick` refreshes the status, address, free space and transfer progress. If a server did not
   start, or Download was not writable yet because the storage was still being mounted, it tries again. The screen shows
   which port is busy (`port_busy`) in place of the address that does not work.
4. `onStop`, or `onPause` when the app is closing, stops the servers and closes all connections.
5. Back closes the app. If data moved during the last 3 seconds, it asks first, with Cancel focused.

### Threads

| Thread | Job |
|---|---|
| main | the screen |
| `WORKER` (one) | starting and stopping servers, touching the disk |
| `smb-accept`, `web-accept` | waiting for connections |
| `smb-client` (up to 24) | one per SMB connection, commands done one after another |
| `web-client` (up to 16) | one per HTTP request |

When a 25th SMB client connects, the connection that has been silent the longest is closed, because phones often
vanish from the network without disconnecting. The web server instead makes the next client wait for a free slot.

### Path of an SMB request

1. `SmbServer` accepts the connection and refuses addresses from outside the local network (`LocalNet`).
2. `SmbConnection.run` reads the 4-byte length and the packet; `frame` splits compound requests into commands.
3. `one` handles a single command: credits, session, signature, response header. Then `dispatch` calls the right method.
4. A failure is an `SmbError` with an NTSTATUS code. It becomes an error response, and the connection continues. A
   damaged packet ends only that connection.
5. The response is signed if needed and sent.

A typical session: `NEGOTIATE` → `SESSION_SETUP` (twice) → `TREE_CONNECT` → `CREATE` → `READ`/`WRITE` → `CLOSE`.

### Choosing the web port

Some TVs have another program on port 8080, or the system redirects that port. `WebServer.start(first, last, addresses)`
therefore tries the ports one by one. After opening a port it connects to itself, at 127.0.0.1 and the TV's address, and
asks for `/api/id`. The answer must contain the random identifier of this server. If someone else answers
(`foreignAt`), the port is dropped and the next one is tried. No answer at all is not treated as proof. SMB has no such
search: its port is always 4450.

### Path of a web request

1. `WebServer` accepts the connection (local network only) and reads the headers (`parse`).
2. `route` picks the action. Every response closes the connection.

| Request | Action |
|---|---|
| `GET /` | the page, with texts in the browser's language |
| `GET /api/id` | random identifier of the running server, for checking the port |
| `GET /api/list/PATH` | folder contents as JSON: `{"items":[{"n":name,"d":isFolder,"s":size}],"free":bytes}` |
| `GET /files/PATH` | download a file |
| `PUT /files/PATH` | upload; `X-Overwrite: 1` allows replacing, `X-Mtime` sets the file time in ms |
| `DELETE /files/PATH` | delete a file (never a folder) |
| `POST /api/mkdir/PATH` | create a folder |

`PUT`, `DELETE` and `POST` need the header `X-SMB2TV: 1`. Errors are bare HTTP codes: 403 no access, 404 not found,
409 name exists, 411 no length, 413 file too large for the drive, 507 no space. The page turns them into sentences.

## 3. The SMB server in detail

**Dialects.** SMB 2.0.2 and 2.1. SMB1 is recognized only when a client starts with it to ask for SMB2. SMB 3 and
encryption are not implemented. The largest single read or write is 1 MB in 2.1 and 64 KB in 2.0.2.

**Commands.** Negotiate, session setup, logoff, tree connect/disconnect, create, close, flush, read, write, ioctl, echo,
query directory, query info, set info. `LOCK` always succeeds without locking anything, because refusing breaks programs
that lock only to be careful. `CHANGE_NOTIFY` is refused, so clients do not see changes by themselves and must refresh.

**Logging in** (`NtlmAuth`). Everyone gets in: anonymous, or any user name as a guest. The only checked account is
`tv` with the password `tv` (NTLMv2). It exists because Windows 11 may refuse guests and require signed packets, and a
signing key has to come from a password. Signing uses HMAC-SHA256.

**Share list** (`SrvSvc`). When a computer asks what is shared, it opens the `srvsvc` pipe on `IPC$`. The app answers
only the two calls needed for that: the list of shares and basic server information.

**Files** (`OpenFile`). Some points worth knowing before changing this code:

- *Announced size.* Windows sets the full size before sending data. On FAT that would fill gigabytes with zeros and
  Windows would time out, so the size is remembered and applied at close.
- *Interrupted copy.* If the connection breaks, the file stays shorter and does not pretend to be complete.
- *Time.* The time set by the client is applied again at close, because later writes would change it.
- *Rename.* Renaming a folder corrects the paths of all files open inside it, in every connection (`SmbServer.renamed`).
- *Letter case.* Windows ignores it and some drives do not, so `Fs` looks for a matching name.
- *File system name.* The server says `NTFS`, since some Windows programs check it before copying over 4 GB.

## 4. The web server in detail

- It is a minimal HTTP/1.1 server: one request per connection, no chunked uploads, no range requests (an interrupted
  download starts from the beginning).
- An upload goes to a hidden `.upload-….part` file and gets its real name only when complete. A broken upload is deleted.
- Files are streamed in 256 KB pieces, so size does not affect memory.
- The page is one file, `web.html`, with its own CSS and JavaScript and nothing loaded from the internet. The open
  folder is kept in the address after `#`, so Back works. Uploads go one at a time. Names starting with a dot are hidden.

## 5. Security

There is no password by design. What is protected:

| Threat | Protection | Where |
|---|---|---|
| Access from the internet | only private, link-local or same-subnet addresses | `LocalNet` |
| Leaving Download with `..` or a symbolic link | the path is checked after resolving links; a link to a file that does not exist is refused | `Fs.resolve` |
| A foreign web page sending commands through the user's browser | `Origin` check, the required `X-SMB2TV` header, `Cross-Origin-Resource-Policy` | `WebServer.parse`, `requireOwnPage`, `head` |
| A foreign domain pointed at the TV (DNS rebinding) | `Host` must be an IP address or `localhost` | `WebServer.HOST` |
| Script hidden in a file name | names are inserted as text, never as HTML; `<` is escaped in the texts | `web.html`, `WebServer.quote` |
| Too large or damaged packets | limits on the size of packets, combined responses and headers, and on sessions | `SmbConnection`, `WebServer` |
| Using up memory or file handles | at most 256 open files per connection and 512 in total, 100,000 names in unfinished folder listings; running out of memory ends one connection, not the app | `SmbServer`, `SmbConnection`, `WebServer` |

Not protected: other people in the same network can read, change and delete files or fill the TV's
storage, and transfers are not encrypted.

## 6. Languages

All texts are in `app/src/main/res/values*/strings.xml`: English in `values`, the others in `values-xx`
(`cs`, `de`, `es`, `fr`, `pl`).

- **The app** uses the TV's language. Android picks the file itself.
- **The web page** uses the browser's language. `WebServer` reads `Accept-Language`, `MainActivity.webTexts` opens the
  resources in the first known language, and the server puts them into the page as JSON in place of `/*TEXTS*/{}`.
- The `language` text holds the code of its file. That is how the code tells a real translation from the English
  fallback.
- Texts named `web_…` belong to the page, which knows them without the prefix: `web_send` is `T.send`.

New language: one new `strings.xml` (see [README](README.md#adding-a-language)). New text on the page: add `web_…` to
every `strings.xml`, add it to `WEB_TEXTS` in `MainActivity`, use it in `web.html`. A missing translation fails lint and
the unit test.

## 7. Files

### Project

| File | Role |
|---|---|
| `settings.gradle`, `build.gradle` | project name, repositories, version of the Android plugin |
| `app/build.gradle` | application id, SDK and app versions, lint rules |
| `gradle.properties`, `gradlew`, `gradlew.bat`, `gradle/wrapper/` | Gradle settings and launcher |
| `.gitignore`, `.gitattributes` | what stays out of the repository, line endings |
| `README.md`, `README.PL.md` | description for users |
| `docs/transfer.svg`, `docs/transfer.PL.svg` | the picture in the README files |
| `SOURCE.md`, `SOURCE.PL.md` | this document |
| `LICENSE` | MIT license |
| `THIRD-PARTY-NOTICES.md` | licenses of third-party code |

### `app/src/main/java/pl/smb2tv/tv`

| File | Role |
|---|---|
| `MainActivity.java` | the only screen: permission, starting and stopping servers, addresses, QR code, progress, choice of texts for the web page |

### `app/src/main/java/pl/smb2tv/core`

| File | Role |
|---|---|
| `SmbServer.java` | SMB port, list of connections and of open files |
| `SmbConnection.java` | one SMB client: all SMB2 commands, signatures, credits. The largest file |
| `NtlmAuth.java` | NTLM login, bare or wrapped in SPNEGO |
| `Crypto.java` | MD4, RC4, MD5, HMAC for NTLM; the first two are often missing from the system |
| `SrvSvc.java` | answers the question "what is shared here" |
| `OpenFile.java` | an open file, folder or pipe, with postponed size and time |
| `Share.java` | name and folder of the share |
| `SmbError.java` | NTSTATUS codes and translating system errors into them |
| `SmbTime.java` | conversion to and from Windows time |
| `Wildcard.java` | matching names to patterns such as `*.mkv` |
| `Buf.java` | building and reading little-endian packets |
| `WebServer.java` | the whole HTTP server |
| `WebTexts.java` | interface: page texts for the browser's languages |
| `Fs.java` | turning a network path into a file that never lies outside the share |
| `LocalNet.java` | is this address from the local network |
| `TransferListener.java` | interface: progress and changed files |
| `Qr.java` | generating the QR code (one size, up to 53 characters) |

### Resources, `app/src/main`

| File | Role |
|---|---|
| `AndroidManifest.xml` | permissions, TV launcher entry, `requestLegacyExternalStorage` |
| `resources/pl/smb2tv/core/web.html` | the web page; a Java resource, so it also works without Android |
| `res/layout/main.xml` | layout of the screen |
| `res/values/strings.xml`, `res/values-xx/strings.xml` | texts |
| `res/values/styles.xml` | colors and styles |
| `res/drawable/button.xml`, `button_text.xml` | button look, with focus visible for the remote |
| `res/drawable-xhdpi/banner.png` | banner on the TV home screen |
| `res/mipmap-xxhdpi/ic_launcher.png` | icon |

### Tests, `app/src/test/java/pl/smb2tv/core`

| File | Role |
|---|---|
| `CoreTest.java` | unit tests: cryptography, paths, patterns, local addresses, choice of the web port, postponed size, completeness of translations |
| `DevServer.java` | runs both servers on a computer |
| `ResTexts.java` | page texts read straight from `strings.xml`, for `DevServer` and the tests |

## 8. Working on the code

Build with tests and lint:

    ./gradlew testDebugUnitTest lintRelease assembleRelease

`DevServer` takes the SMB port, web port (if busy, it tries the next 10 and prints the one used), folder and optionally the `res` folder (default `app/src/main/res`):

    DevServer 4450 8080 /tmp/download

Then, for example, `smbclient -p 4450 -N //127.0.0.1/Download` and `http://127.0.0.1:8080/`.

**New version.** Raise `versionCode` and `versionName` in `app/build.gradle`, build, and sign with the same key as
before. Android installs an update only when the id and the key are the same and `versionCode` is not lower. The key and
its passwords are not in the repository.

**Changing the ports or the share name.** Constants at the top of `MainActivity`. A port below 1024 will not work
without root.

## 9. Known limits

- Port 445 is not available to ordinary Android apps, so Windows older than 11 24H2 can use only the web page.
- `targetSdk` is 29 on purpose. The ordinary permission window is then enough; newer targets need "all files access",
  which many TVs cannot turn on. For this reason the app is not suitable for Google Play.
- The app shows and encodes in the QR code only an IPv4 address.
- No SMB 3, encryption, file locks or change notifications; no resuming in the web page.
