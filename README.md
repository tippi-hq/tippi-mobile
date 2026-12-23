# tippi mobile

The iPhone and Android apps for [tippi](https://tippi.dev). They let you follow and steer your agents
from your phone. The agents themselves run on your computer or your own server.

**Status: just started.** The iPhone app can pair with a computer or server, and do nothing else yet.
See [`docs/roadmap.md`](docs/roadmap.md).

## How it works

- You pair the phone with a computer or server by scanning a one-time code. There is no account.
- The phone connects to it directly, or through the
  [tippi relay](https://github.com/tippi-hq/tippi-cloud). Everything is encrypted end to end.
- The app loads its screens from the tippi you paired with, and keeps a copy for when it is offline.

## Where things are

| Path | What it is |
| --- | --- |
| `ios/` | The iPhone app, in Swift |
| `android/` | The Android app, in Kotlin |
| `docs/` | How it works and why. Start with [`architecture.md`](docs/architecture.md) |

## Contribute

Read [`AGENTS.md`](AGENTS.md) first. It applies to people and coding agents alike. Report security
problems privately: see [`SECURITY.md`](SECURITY.md).

## License

Apache-2.0
