# Architecture

Two thin native apps, one per platform. They pair with the user's computers and servers, keep an
encrypted link to each, and show tippi's web UI. Agents never run on the phone.

## Who does what

| Repo | Owns |
| --- | --- |
| `tippi` | The engine, the web UI with its phone layouts, the desktop apps, the engine's API |
| [`tippi-cloud`](https://github.com/tippi-hq/tippi-cloud) | The relay, and the pairing and encryption protocol |
| `tippi-mobile` (this one) | The iPhone and Android apps |

```
 phone                                                     computer or server
┌───────────────────────────────┐                        ┌──────────────────┐
│ web view: tippi's web UI      │                        │ engine           │
│        ▲ bridge               │    encrypted, direct   │  serves the UI   │
│        ▼                      │    or by the relay     │  runs the agents │
│ native: pairing, keys, link,  │◄──────────────────────►│                  │
│ saved copy, push, camera      │                        │                  │
└───────────────────────────────┘                        └──────────────────┘
```

## The web UI

- **It comes from the newest engine the phone is paired with,** and the app keeps a copy for offline
  use. It is never bundled into the app.
- **Chats, projects, approvals and settings are web UI,** so they belong in the `tippi` repo. If a
  change can be made there, it should be.
- **What the app shows by itself** is what has to work before there is a web UI: pairing, connecting
  for the first time, and saying what went wrong.

## The bridge

- The web UI asks the app for something by name, such as opening the camera. It is the same bridge as
  the desktop apps have.
- **Either side can be older.** The web UI does without a handler the app doesn't have. So never change
  what a shipped handler takes or returns: add a new one.
- Only tippi's own page can use it, never a frame: artifacts are pages that agents wrote.

## Pairing and encryption

- **The protocol is version 2 of tippi cloud's
  [`docs/protocol.md`](https://github.com/tippi-hq/tippi-cloud/blob/main/docs/protocol.md).** Both apps
  follow it exactly.
- **It is native code, written once in Swift and once in Kotlin.** The web view can't do it: iPhone's
  has no post-quantum key exchange. It also has to work before there is a web UI, and when a push wakes
  the app with no page open.
- **Shared test vectors keep the two honest.** tippi cloud publishes them, and each app has to
  reproduce every one. `test-vectors/` is a copy.
- **A phone uses one relay:** the one its machines are on. The first code decides which. A QR code names
  its relay. A typed code can't, so without any machines it is looked for on tippi's own,
  `relay.tippi.dev`.
- **A code that the user didn't type is never used without asking,** whether it came from a link or the
  camera.
- **Deleting the app ends its pairings on this phone.** The iPhone's Keychain keeps the keys of a deleted
  app, and iOS doesn't tell an app that it goes. So the next install deletes them before anything else.

| Job | iPhone | Android |
| --- | --- | --- |
| Key exchange (X-Wing) | libsodium 1.0.22 or later | libsodium 1.0.22 or later |
| Signatures (Ed25519) | libsodium | libsodium. Older versions of Android may not offer it to apps |
| Typed codes (CPace) | libsodium's ristretto255 | libsodium's ristretto255 |
| AES-256-GCM | CryptoKit | The system's `javax.crypto` |
| Keeping the keys | Keychain | Encrypted with an Android Keystore key |
| Direct links | The web view's WebRTC | The web view's WebRTC |

## What devices say to each other

Inside the encrypted link, messages are JSON objects with a `type`. A device ignores a type it doesn't
know, because the other one may be newer.

| Type | Fields | When |
| --- | --- | --- |
| `name` | `name`: what the device calls itself, at most 64 characters | Whenever it connects, and right after pairing |
| `request` | `id`, `method`, `path`, `headers`, `body`, `more` | The phone asks the engine for something |
| `response` | `id`, `status`, `headers`, `body`, `more` | The engine's answer starts |
| `part` | `id`, `n`, `body`, `more` | The next part of a request or an answer |
| `cancel` | `id` | Either side gives up on a request |

If the relay answers that the two aren't paired, the other device has unpaired in the meantime.

### Requests

The phone uses the engine's own API, the one that the web UI on the computer uses. A request over the link
is an HTTP request in all but its wrapping.

- **`id`** is 16 random bytes as base64url, new for every request.
- **`body`** is one part of the content, compressed by itself with raw deflate (RFC 1951) and written as
  base64. It is left out when there is none. **`more: true`** says that another part follows. A part is
  small enough for the message to fit the protocol's 64 KB, and whoever receives one that unpacks to more
  than 1 MB ends the request.
- **`n`** numbers the parts: 1 for the first `part`, then 2, and so on. The relay may drop a message, so
  whoever receives a part out of order ends the request. A request with a hole in it never runs, and an
  answer with one is never shown as whole.
- **`headers`** have lower-case names. A request carries only `content-type` and `range`. An answer carries
  all of the engine's, among them the content security policy, but never `set-cookie`.
- **Events** are the answer to `GET /v1/events`, which never ends: one JSON object a line. When there is
  nothing to say for 30 seconds, the engine sends a part without a body. After 45 seconds of silence, the
  phone takes the link for dead.
- **Answers take turns,** and at most 8 parts wait for their receipt at once. So a large file doesn't hold
  up a chat.
- **When the link drops, or a message gets no receipt, the requests it affects end.** Whoever ends one says
  so with `cancel`, and a `part` for a request that a device doesn't know gets a `cancel` too. The phone may
  repeat a `GET` by itself. For anything else it says that it doesn't know whether it worked.
- **Limits:** 32 open requests for each phone, 1 MB and 100 parts for a request, 10 MB for an answer that ends. Of
  events there is one stream, and so there is of an agent's browser. The newest counts. A larger file goes in
  pieces: see Files.
- **What the engine answers by itself**, with only a status: 400 for a request it can't read or that lost a
  part, 408 when the next part takes 45 seconds, 413 when it or its answer is too large, 429 for one too many
  at once, and 500 when the answer failed before it started.

### What a phone may ask for

A paired phone acts for its user, so it may use the whole API under `/v1/`, except for `/v1/phones`. Someone
with a stolen phone could otherwise pair a second one, which would stay after the user unpairs the first.
The engine refuses everything outside `/v1/` except the files of the web UI.

The engine runs these requests itself. The key to its local port never leaves the computer.

### How the page reaches the engine

| | iPhone | Android |
| --- | --- | --- |
| The page's own files, images and video | `WKURLSchemeHandler` | `shouldInterceptRequest` |
| API calls and events | The bridge | The bridge |

API calls use the bridge because Android doesn't hand over the body of a `POST` that it intercepts. The
page says what it wants, never which keys or device IDs to use.

**The page's address** is `tippi-app://app/` on an iPhone. WebKit counts it as secure, so the clipboard,
`crypto.subtle` and WebRTC work there. Cookies don't, and nor does the camera, which is native anyway. On
Android it is a made-up `https` address, random for each machine: a page can let the network hear of its
address, so it says nothing about the machine. What the page stores is kept apart for each machine.

**The bridge** is `window.tippiPhone`, with `postMessage(text)` and `onmessage`, on both platforms. The page
sends JSON: `request` and `cancel` as over the link, but with the whole content in one `body`, as base64 that
isn't compressed. It gets back `response`, `part` and `cancel`, without `n`, because the app has already
checked that nothing is missing. `machines` opens the app's own list of paired machines, where the user
switches, pairs and unpairs.

The app keeps "Connecting to…" on screen until the page has drawn something, because its files can take seconds to
come the first time. A script of the app's own waits for the web view's `first-contentful-paint`, and sends `drawn`.
Should that never come, the app shows the page 15 seconds after its files are there. The web UI has no part in
it, so it works with the web UI of any version.

`notifications` is about whether the app may show any. Its `ask` is `permission` to find out, `request` to have
the system ask the user, or `settings` to open the phone's settings for the app. The app answers with
`notifications`, the same `id` and `ask`, and a `permission`: `granted`, `denied` or `undetermined`.

`pick`, `shared` and `file` are about files on the phone: see Files.

### The saved web UI

- `GET /v1/web-ui` answers with `policy`, the content security policy that every page of it runs under, and
  `files`, each with its `path`, `type`, `size` and `sha256`. The app checks every file
  against that list, and again each time it reads one from the saved copy.
- The first time, the app fetches what the page asks for, about 0.5 MB, and the rest afterwards. A new
  version replaces the saved one only once it is complete.
- **The web UI from one machine can reach only that machine.** Otherwise a machine that has been broken
  into could use the phone to control all the others. Showing several machines in one list therefore needs
  a web UI that tippi signed. A copy that someone built themselves stays with its own machine.

## Files

Files go over the encrypted link like everything else, in pieces of at most 1 MB. A file can be 50 MB, which is
what the engine takes from the computer too. Larger ones have to wait until the relay can transfer files, or
until devices link directly.

### To the machine

1. `PUT /v1/uploads/<id>?at=<offset>` adds a piece, as `application/octet-stream`. `<id>` is a UUID the page makes
   up. The answer is `{ "size": … }`, all that the engine has. The same piece again changes nothing.
   A piece that would leave a hole gets a 409.
2. `GET /v1/uploads/<id>` answers with the same `size`, or 0 for one it doesn't know. So an upload that was cut
   off goes on where it was, also after the app was closed. Both answers also have the `attachment`, once there is one.
3. `POST /v1/sessions/<chat>/uploads?name=…&upload=<id>` attaches it to the chat, as if it had come in one piece.
   Asked again, because the answer was lost, it answers the same and attaches nothing twice.

The engine deletes what nobody attached after a day, and keeps at most 1 GB of it. A piece beyond that gets a 413.

### From the phone's own apps

The page decides what to do with a file. The app gets it, because only the app can.

- **`pick`** has the user pick files. `from` is `photos`, `camera` or `files`, and `original: true` leaves them as
  they are. The app answers with `picked`, the same `id`, and `files`: each a `name`, `type`, `size` and
  `path`. The list is empty if the user picked none.
- **The page reads `path` from its own address,** `/picked/<random>`, like any file of its own. The app deletes the
  file once it was read, and whatever is left the next time it starts. A file over 50 MB has no `path`, so the page
  can say so.
- **Photos become JPEGs** of at most 2,000 pixels a side, and videos 720p, unless they are smaller already.
  That also drops where they were taken. `original` keeps everything.
- **What the phone can't read as a photo or a video stays as it is,** whatever its name says, and so do pictures that
  aren't photos, such as a Photoshop file.
- **`shared`** asks what other apps have shared with tippi. The answer has `files` as above, `text`, and `shares`, the
  IDs of what it is made of. `waiting: true` says that the app is still making something smaller. The app also says
  `shared` without an `id` when any of this changes, and the page then asks again.
- **The app keeps what was shared until the page says `taken`,** with the `shares` that the user put in a chat or didn't
  want after all. Until then it is there again for a page that was reloaded, or for that of another machine, and on
  an iPhone also after the app was closed. The page lets the user pick a new or an existing chat, and puts it in
  the message box. **Nothing is sent until the user sends it.**
- On an iPhone, sharing goes through an extension, which leaves the files in a folder that it has in common with
  the app (an App Group). iOS gives it no way to open the app, so it says to open tippi. On Android the app itself
  opens.

### To the phone's own apps

**`file`** opens or saves a file from the machine: `ask` is `open` or `save`, with the `path` to `GET` and a `name`.
The app fetches it in pieces, with `range`, and hands it to the system: a preview that can share it on an iPhone, or
whichever app the user picks on Android. It answers with `file`, the same `id`, and `status`: `done`, `cancelled`,
`too-large` or `failed`. It only fetches from `/v1/projects/`, by a path without `.` or `..` in it, and keeps
the file no longer than that takes. One that another Android app has opened stays until tippi's next start, because
that app may still be reading it.

On Android, the system may end tippi while the user is in the camera, a picker or the save screen. What they chose
there is then lost, and they have to choose it again.

## An agent's browser

The user takes over from the phone for a sign-in, a one-time code or a CAPTCHA. It is all in the web UI, and the
apps have no part in it but to carry two more requests.

- **`GET /v1/browser/live?session=<chat>&tab=<tab>`** answers with what the computer's live view gets from its
  socket, one JSON object a line: the chat's tabs, and pictures of the one shown. Like events, it never ends.
- **Pictures are JPEGs of at most 1,024 pixels a side,** and at most about 7 a second. The next one is sent once the
  phone has the one before. On a slow link the user sees fewer of them, but never old ones, and a chat isn't held up.
- **`POST /v1/sessions/<chat>/browser/input`** carries up to 100 taps, keys and scrolls for one `tabId`, in order.
  The page sends the next only once this one was answered. It doesn't repeat one without an answer, because the
  browser may have got it. It drops what was waiting behind it, and tells the user to look first.
- **Only a tab that the agent handed over takes input.** For any other the engine answers 409. Letting go of a key or a
  button is the exception, and does nothing there: pressing it may have been what ended the handover.
- **tippi never logs or keeps what the user types,** on the phone or the computer. Passkeys and Touch ID only work
  at the computer, and the page says so.

## Push

- **A push says nothing:** no names, no text, no IDs of chats. The phone then fetches the news over the
  encrypted link. tippi cloud's `docs/protocol.md` says how a machine wakes a phone.
- iOS closes connections when the app isn't open, so push is the only way to reach the phone then.

### Registering

1. The user allows notifications. The web UI asks at the right moment, through the bridge.
2. The app makes a wake key for each machine and registers it at `relay.tippi.dev`, with the phone's push
   token and a proof that this is the real app: App Attest or Play Integrity. This is so whichever relay the
   phone is paired through. On Android the token is Firebase's installation ID.
3. It gives the key to that machine: `PUT /v1/notifications/phone/key`, over the encrypted link.

It does so again when the push token changes, and every 30 days. A machine that is paired anew is given its
key again. When a machine is unpaired, or the user turns notifications off, the app has the relay forget the
key. If the relay can't be reached, it asks again later.

### When a push arrives

1. The app connects and asks each machine for `GET /v1/notifications/phone/news`: `notices` to show, and the
   IDs of those `withdrawn`, because they are answered or read.
2. It shows them, takes back the withdrawn ones, and says so with `POST /v1/notifications/phone/news/told`: the
   IDs `shown` and the IDs `withdrawn`. A machine repeats its news until then, and a notice with an ID that is
   already on screen isn't shown twice.
3. If it can't fetch the news in time, it says "There's news from one of your machines." An iPhone has to show
   something for every push.

Each machine has 10 seconds, 256 KB and 50 notices, so that none can keep the others' news from the user.

On an iPhone a notification service extension does this, and has 30 seconds. On Android the app itself does,
when it gets a data message, and has 20.

- **On Android only the app shows notifications.** Google's library would show a message that carries text by
  itself, so the app takes that part away first.

- **The iPhone's extension only reads.** It is a process of its own, and shares the app's item in the
  Keychain. Were both to write to it, one could undo what the other did. So the app alone pairs, unpairs and
  saves.
- **With the app on screen, only the app connects,** because a relay keeps one connection for each device. It
  then shows notices itself, but none about the chat that is being shown.
- **A notice opens its chat.** The app loads the page's address for that chat, on that machine's page. It
  never approves or answers anything.

## Decisions

| Decision | Why |
| --- | --- |
| A repo of its own | Its own tools, signing keys and store reviews, on its own schedule |
| One repo for both apps | They follow the same protocol and bridge, and a feature should reach both |
| Native shells, not a cross-platform framework | The screens are already shared as web UI. What is left is each platform's own features |
| `dev.tippi.mobile` is the app ID on both | It matches the Mac app's `dev.tippi.mac`, and can't change once an app is in a store |
| iOS 17 and Android 10 or later | Set in tippi's feature spec |
| On Android, Google's own libraries for push and Play Integrity | Google offers no other way to either. Their licences are the exception in `AGENTS.md`. The ones for analytics stay out, and the metrics that Firebase can export stay off |
| The values of tippi's Firebase project come from whoever builds the app | They are no secret, but only the real app can use them. Without them the app works, and nothing can wake it |
| Files go in pieces over the link, up to 50 MB | It needs nothing new in the relay, and carries nearly everything people send from a phone. A relay is no place for more, so larger files wait for its own file transfer |
| Media is shrunk by the app, not the page | A web view can't re-encode video, or read every photo a phone takes |
| Copies built by others can't be woken by push | App Attest and Play Integrity tell tippi's relay which app asks to be. They can't prove more than that: a relay can't tell a phone from a computer, and nothing proves what a computer runs. So a copy can still pair and connect |

## Open questions

Answer these here before writing the code they affect.

- **Direct links with no page open.** WebRTC is in the web view, so a push would go through the relay.
- **How much an iPhone can do when a push arrives.** Fetching, decrypting and showing the news has to
  fit the little time and memory iOS gives it. It works in the simulator, which has no such limits. Try it on a
  real iPhone before this counts as done.
- **How tippi signs the web UI,** and what keeps an old, signed version with a known hole from being used.
  Needed before chats from several machines are shown in one list.
