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
- **Limits:** 32 open requests for each phone, 1 MB and 100 parts for a request, 10 MB for an answer, and one
  stream of events, of which the newest counts. Larger files wait for step 6, which sends them another way.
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

### The saved web UI

- `GET /v1/web-ui` answers with `policy`, the content security policy that every page of it runs under, and
  `files`, each with its `path`, `type`, `size` and `sha256`. The app checks every file
  against that list, and again each time it reads one from the saved copy.
- The first time, the app fetches what the page asks for, about 0.5 MB, and the rest afterwards. A new
  version replaces the saved one only once it is complete.
- **The web UI from one machine can reach only that machine.** Otherwise a machine that has been broken
  into could use the phone to control all the others. Showing several machines in one list therefore needs
  a web UI that tippi signed. A copy that someone built themselves stays with its own machine.

## Push

- A push says nothing: no names, no text, no IDs of chats. It wakes the app, which fetches the news
  over the encrypted link.
- iOS closes connections when the app isn't open, so push is the only way to reach the phone then.

## Decisions

| Decision | Why |
| --- | --- |
| A repo of its own | Its own tools, signing keys and store reviews, on its own schedule |
| One repo for both apps | They follow the same protocol and bridge, and a feature should reach both |
| Native shells, not a cross-platform framework | The screens are already shared as web UI. What is left is each platform's own features |
| `dev.tippi.mobile` is the app ID on both | It matches the Mac app's `dev.tippi.mac`, and can't change once an app is in a store |
| iOS 17 and Android 10 or later | Set in tippi's feature spec |
| Copies built by others can't use tippi's own relay | App Attest and Play Integrity tell it which app is asking. A self-hosted relay doesn't need them |

## Open questions

Answer these here before writing the code they affect.

- **Direct links with no page open.** WebRTC is in the web view, so a push would go through the relay.
- **How much an iPhone can do when a push arrives.** Fetching, decrypting and showing the news has to
  fit the little time and memory iOS gives it. Try this early.
- **How tippi signs the web UI,** and what keeps an old, signed version with a known hole from being used.
  Needed before chats from several machines are shown in one list.
