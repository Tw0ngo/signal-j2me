# SignalME

A Signal client for Java ME phones (MIDP 2.0 / CLDC 1.1), tested on a Motorola Razr V3xx.

Feature phones can't run the Signal protocol or modern TLS, so SignalME pairs a small MIDlet with
a self-hosted bridge. The bridge runs signal-cli as a linked device and exposes a compact,
encrypted API that the phone can handle over plain HTTP.

## Features

- Chat list with unread counts and avatars
- Conversations with paging, inline photos and stickers
- Sending text, and photos taken with the phone's camera (with optional caption)
- Starting new chats by name or number
- Saving received photos to the phone

## Requirements

- An always-on Linux box (a Raspberry Pi is fine) with Node.js 18+
- [signal-cli](https://github.com/AsamK/signal-cli), linked to your account as a secondary device
- A MIDP 2.0 phone with a data connection (GPRS is enough)

## Server setup

```sh
signal-cli link -n SignalME          # scan the QR code with Signal on your smartphone
cd server
npm install                          # includes sharp, used to scale images for the phone
cp .env.example .env
node -e "console.log(require('./j2me').newKey())"   # generates the key you'll enter on the phone
```

Minimal `.env`:

```sh
SIGNAL_ACCOUNT=+49...         # your Signal number
J2ME_KEY=...                  # the generated key
J2ME_HOST=0.0.0.0             # or a VPN address (Tailscale, WireGuard)
J2ME_PORT=8083                # HTTP API
J2ME_TCP_PORT=8084            # optional persistent connection
```

Then `npm start`. The server manages `signal-cli jsonRpc` itself, so don't run another signal-cli
instance for the same account.

### Exposing it

The phone needs to reach `http://<host>:8083/j2me`, and optionally TCP 8084 for the persistent
connection, which saves round trips and permission prompts. Either forward both ports on your
router, or keep the server on a VPN and put a public VPS in front of it.
[`deploy/`](deploy/) has a Caddy config and a systemd socket forwarder for the latter.

## Installing the app

Open **http://signal.twongo.de/app/** in the phone's browser and install `SignalME.jad`. On first
launch, enter your server URL and key under **Settings**.

The MIDlet is unsigned, so expect a network permission prompt. Many phones also deny unsigned
apps file access, which is why photos are sent from the in-app camera and saved through the
phone's browser.

## Building

Requires Docker and curl. The CLDC/MIDP stubs and ProGuard are fetched from Maven Central and
verified by SHA-256.

```sh
cd midlet
./build.sh [server-url] [jar-url-base]
```

- `server-url` presets the server address (stored in the JAD as `SignalME-URL`).
- `jar-url-base` sets an absolute `MIDlet-Jar-URL`, which some phones (Motorola among them)
  require for JAD installs. Without it the JAD points to `SignalME.jar` relative to itself.

Output goes to `midlet/dist/`.

## Security

- **The bridge sees your messages.** Signal's end-to-end encryption terminates at signal-cli,
  as it would with Signal Desktop. Host it on hardware you control.
- **Phone ↔ bridge** traffic is encrypted with ChaCha20 and authenticated with HMAC-SHA256,
  using keys derived from the 26-character key. Replays are rejected via a ±10 min clock window
  and a nonce cache.
- **No forward secrecy.** A leaked key exposes previously recorded traffic. Rotate it if the
  phone is lost.
- **CLDC has no crypto API**, so the MIDlet ships its own implementation. It interoperates
  with Node's built-in crypto on the server side, but hasn't been independently audited.
- Photo download links don't require the key; they carry a random 80-bit token and expire
  after 15 minutes.

## License

GPL-3.0, see [LICENSE](LICENSE).

Copyright (C) 2026 Sunny
