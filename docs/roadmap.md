# Roadmap

Each step works on iPhone and Android before the next one starts. It is tested on a real iPhone, and on
an Android emulator. Before step 8, everything is tested on real Android phones too.

| Step | What | Needs first |
| --- | --- | --- |
| 1 | Both apps open, and CI builds and tests them | |
| 2 | Pair through the relay and exchange encrypted messages, with tippi cloud's own client as the other device | Test vectors from tippi cloud |
| 3 | Load the web UI from the engine and keep a copy. Chats, projects, approvals, settings | A desktop tippi that connects to the relay. Phone layouts in the web UI |
| 4 | Offline: read saved chats, and queue messages | |
| 5 | Push notifications, and proving the app is ours | Push in the relay |
| 6 | Photos, camera, files, sharing into tippi. At most 50 MB each, until the relay can transfer larger ones | |
| 7 | Take over an agent's browser from the phone | |
| 8 | App Store and Google Play | An outside security review of the protocol and both apps. A full test on real Android phones |

## What the first release does

- **Pairing:** scan or type a one-time code from a computer or server. No account.
- **Chats:** one list from every paired machine, newest first. Start new chats, carry on old ones,
  approve or deny with a tap.
- **Offline machines:** their chats stay readable. New messages wait as "Waiting to send", and can be
  edited or cancelled until they go.
- **Files:** attach photos, camera shots and files, share in from other apps, and browse project files.
  Photos and videos are shrunk unless the user picks Send original.
- **Browser:** take over for a sign-in, a one-time code or a CAPTCHA.
- **Notifications:** the same events as on the computer, with their own switches. The phone stays quiet
  while the user is active on the computer.

## Out of scope for now

- Running agents on the phone
- Voice mode. Keyboard dictation works
- Live Activities and home screen widgets
- An app lock with Face ID or a fingerprint
- A terminal
