# NooK RELAY

The optional signaling/relay server for **NooK+** (https://semweb.solutions/nook).

It is a small bridge between two phones: calls, voice/video messages and files
that are too big for SMS pass through it from one phone to the other. It
**stores nothing** and **cannot read** what is encrypted end to end. Using it is
optional — NooK+ works over SMS alone ("Only SMS" mode).

Part of the NooK+ project. The NooK+ app is licensed under the GNU GPLv3; this
`relay/` server is a separate program, licensed under the **GNU AGPLv3** — see
`relay/LICENSE`. The AGPL ensures that anyone who runs a (possibly modified)
relay as a network service must offer its source code.

## Requirements
- Python 3.x
- `pip install -r requirements.txt`  (websockets, python-dotenv)

## Configuration
Copy `.env.example` to `.env` and set at least `SECRET_KEY` (a long random
string). `.env` is git-ignored and must never be committed. Every other knob has
a sane default — see `.env.example` and the `CONFIG` dict in `sigrelayserver.py`.

## Run (development)
    python sigrelayserver.py            # --debug for verbose, --quiet for errors only

## Run (production, systemd)
See `deploy/signaling-relay.service`: put it in `/etc/systemd/system/`, adjust
`User` and `WorkingDirectory`, then:

    sudo systemctl daemon-reload
    sudo systemctl enable --now signaling-relay.service

## TLS
Terminate TLS in a reverse proxy (e.g. nginx + certbot) and forward to the
relay's local port; the relay speaks plain WebSocket behind the proxy.

## What it sees / keeps
Nothing is stored. Logs identify rooms and devices only by a 6-character hash
fingerprint. The heartbeat cadence is adaptive (5 s during a call, 10 s idle) to
spare the phone's radio, and fair queueing keeps voice and short messages ahead
of large file transfers without ever disconnecting anyone.
