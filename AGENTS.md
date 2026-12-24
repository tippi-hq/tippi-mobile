# AGENTS.md

Instructions for every coding agent and human contributor in this repo.

These apps hold the keys to people's agents and private messages, and people will read the code to
check that trust. **Every line must earn its place.**

## Read first

Read these before you change anything. They are binding.

| Doc | Governs |
| --- | --- |
| `docs/architecture.md` | The parts, what each may do, the decisions behind them, and what is still open |
| `docs/roadmap.md` | What to build, in which order, and what is out of scope |
| [tippi cloud's `docs/protocol.md`](https://github.com/tippi-hq/tippi-cloud/blob/main/docs/protocol.md) | Pairing, encryption and every message on the wire |

If a task needs something these docs don't allow, **stop and propose a change to the doc.** Never
work around a decision in code. If a requirement is unclear, ask. Don't guess.

## Repo layout

```
ios/            the iPhone app, in Swift
android/        the Android app, in Kotlin
docs/           the binding docs above
test-vectors/   the protocol's test vectors. Copied from tippi cloud, so never edited here
```

- No `utils/`, `helpers/` or `common/` folders. Code lives next to the feature that uses it.

## Build and test

Run these from the top of the repo. CI runs the same ones.

| App | Needs | Command |
| --- | --- | --- |
| iPhone | Xcode 27 | `xcodebuild test -project ios/Tippi.xcodeproj -scheme Tippi -destination 'platform=iOS Simulator,name=iPhone 17'` |
| Android | JDK 21 or newer, the Android SDK with NDK 30.0.16248370 and CMake 3.31.5, and an emulator or phone | `cd android && ./gradlew build connectedDebugAndroidTest` |

After changing an Android dependency, run `./gradlew :app:dependencies --write-locks` in `android/`, and
commit the lockfile.

## Keep the apps thin

- **If the web UI can do it, it belongs in the `tippi` repo.** Native code is for pairing, the encrypted
  link, the saved copy, and what only the phone can do: push, camera, share sheet, shrinking media.
- **No business logic here.** The engine decides. The app carries and shows.
- **Both platforms do the same thing.** A change to one says in its PR when the other follows, or why it
  doesn't need to. Use the same names for the same things in Swift and Kotlin.

## Security rules

Breaking any of these is a blocking review comment.

- **Follow the protocol exactly.** Never change it here: it changes in tippi cloud first, with a new
  version number. Each app must pass tippi cloud's test vectors.
- **Never write your own cryptography.** Use libsodium and the system's own. Only the code that
  implements the handshake and its records may combine primitives.
- **Keys never leave native code.** They live in the Keychain, or encrypted with an Android Keystore
  key. They are never given to the web view and never in a backup.
- **Only tippi's own page can use the bridge,** never a frame. Validate everything the page sends.
- **Treat everything that arrives as hostile:** pairing codes, links, pushes, shared files, relay
  messages and anything from a paired device. Check it before you use it.
- **A link that opens the app never acts.** It may open a chat or start pairing, and pairing always asks
  the user first.
- **A push carries nothing private,** and a notification never holds more than the user allowed.
- **Never reuse a nonce.** Each session key has one counter that only goes up.
- **Fail closed.** If a check fails, drop the message or end the session. Never fall back to weaker
  encryption, or add a switch that turns it off.
- **Never log** keys, pairing codes, device IDs, message content or file names.
- Never commit secrets: signing keys, store or push keys, provisioning profiles, `.env` files.

## Code rules

### Write less
- Solve the requirement in front of you. No speculative options or abstractions.
- Remove dead code, unused resources and commented-out code in the same PR.
- Three similar lines beat a premature abstraction.
- No `TODO` or `FIXME` without a linked issue.
- If a file passes about 300 lines, it is probably doing two things.

### Swift
- SwiftUI around a `WKWebView`. Swift concurrency, with strict checking on. Runs on iOS 17.
- No force unwraps (`!`), `try!` or `as!`. Where one is truly unavoidable, say why in one line.

### Kotlin
- Coroutines for anything that waits. Runs on Android 10 (API 29).
- No `!!`, and no unchecked casts. Where one is truly unavoidable, say why in one line.

### Naming and comments
- Names say what something is, in plain English.
- Comments explain **why**, never what. Public functions get one short doc line.
- Errors are typed and never swallowed.

## Dependencies

- Prefer the platform. Each new dependency needs a sentence in the PR: why, and why the platform won't
  do.
- Pin exact versions and commit the lockfiles.
- Licences: MIT, BSD, ISC or Apache-2.0. No GPL, LGPL, AGPL, MPL, SSPL or "source-available" code.
  - One exception: what Android's push and Play Integrity need from Google, which is under Google's own terms:
    `com.google.android.gms:play-services-*` and `com.google.android.play:*`. Nothing else may use them.
- No analytics, advertising or crash-reporting SDKs.

## Tests

- Every behaviour change ships with a test. Every bug fix ships with a test that failed before it.
- Test behaviour, not implementation.
- Security rules need tests that attack them: a tampered message, a replay, a used code, a frame that
  calls the bridge.
- Say in the PR which devices and system versions you tried. Pairing, push and the camera need a real
  iPhone. On Android an emulator will do until the roadmap's full test on real phones.

## Workflow

1. Work on a branch, never on `main`. One concern per PR.
2. Use Conventional Commits: `feat:`, `fix:`, `refactor:`, `test:`, `docs:`, `chore:`.
3. Before you say you're done, build and test each app you changed.
4. Re-read your own diff. Remove debug code, stray files and noise.
5. Get a code review from another agent or person, and fix what it finds.
6. Open a PR that says what changed, why, and how it was tested. Update the docs in the same PR.

Don't:
- submit to a store, or change anything in a store or push account, without being asked to
- silence a failing test, lint rule or compiler error to make CI pass
- reformat code you aren't otherwise changing
- discuss a suspected vulnerability in a public issue or PR (see `SECURITY.md`)
