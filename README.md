# NooK+ · No One Knows

**Strongly encrypted SMS for Android. Optional NooK+ relay for encrypted calls, voice messages, videos and documents.**

Open source · AES-256 · Post-quantum ready · No Google services

[Website](https://semweb.solutions/nook/) · [Download](https://github.com/redskate/nook/releases) · [Installation guide](https://semweb.solutions/nook/install.html) · [FAQ](https://semweb.solutions/nook/faq.html)

Version 1.9.142.442 · Android 8 and later · English, Italian, German, French

NooK+ encrypts the SMS between you and the people you trust. SMS work without Internet. Optionally, the NooK+ relay adds everything that is too big for an SMS. It is free of charge, and it cannot read what you encrypt. No account, no advertising, no trackers.

Your partner needs NooK+ too.

## Features

**Messages**
- SMS encrypted with AES-256-GCM. When you are both connected to the relay, messages can use it instead of SMS.
- Optional receipts: your partner could decrypt the message, could not, or has seen it — a receipt can also carry the real time it was first read.
- Encrypted photos, voice messages and video messages, taken inside the chat and never stored in the gallery.
- Documents are kept encrypted inside NooK+. A copy leaves only with "Save as…". You can reopen the documents you sent, not only the ones you received.
- Open text and PDF files in a built-in viewer, inside NooK+ and screenshot-protected — nothing is written out in the clear.
- Files wait on your phone, encrypted, and leave by themselves when you are both connected.
- NooK+ quietly catches up: a background rescan makes sure no SMS from a trusted contact slips through.

**Calls**
- A new key for every call, checked with your shared password.
- If your partner is not connected, an encrypted SMS makes their phone ring.
- The screen shows how good the connection is. After an interruption the call stays open for up to one minute and reconnects by itself.
- Nobody answers? NooK+ can call again automatically. Not a good moment? "Call me back in 10 minutes, 30 minutes or an hour".

**Protection**
- Exchange the key with a QR code, from screen to camera, in a few seconds.
- App lock, encrypted database, no screenshots, warnings about third-party keyboards and rooted phones.
- Even over the relay, a file's name, size and comment travel encrypted.
- **Pure SMS mode:** one switch turns off relay, calls, files and the automatic checks on GitHub.

## Installation

NooK+ is not on the Play Store, by choice. Install it with [Obtainium](https://obtainium.imranr.dev/), which also keeps it up to date, with a computer and ADB, or by hand from the [releases](https://github.com/redskate/nook/releases). The [installation guide](https://semweb.solutions/nook/install.html) explains each way.

Play Protect may warn you or block the installation, because NooK+ reads and sends SMS and does not come from the Play Store. You do not have to believe us: the code is here.

First steps:
1. Read the notice and grant the permissions.
2. Create a chat with your partner.
3. Exchange a key with the QR code, or agree on a password by voice.

**A new chat starts with encoding only, without a password: this is not secure.** Exchange a key before you write anything private.

## Security

| | |
|---|---|
| Messages (SiSa) | AES-256-GCM. The keys come from your shared password through PBKDF2 and change every day. |
| QR key | Random, more than 256 bits. It never travels over any network. |
| Calls | ECDH P-256 for every call, mixed with the shared password. |
| Files | High: AES-256 with the shared password. Low: only encoded, not encrypted. |

"Post-quantum ready" means: with a strong shared secret, such as the QR key, no known quantum attack is practical. The future weakness of ECDH does not open the calls, because the shared secret is part of the key. NooK+ does not use new post-quantum algorithms such as ML-KEM: you exchange the key yourselves, not over the network.

What you should know:
- A short or obvious password is the weak point, not AES-256. Use the QR code, eight random words, or at least 32 random characters.
- Never exchange the key through NooK+ or SMS: that is the very path you want to protect.
- Your mobile operator sees who sends an SMS to whom and when.
- The relay sees IP addresses, connection times and the amount of data. It can read what you send with the Low level. It cannot read encrypted messages, calls or files sent with the High level, nor a file's name, size or comment — those are encrypted too. It stores nothing.
- Whoever learns your password can also read earlier messages they have intercepted.
- There is no copy of your passwords, chats or documents anywhere else. Uninstalling NooK+ deletes them. Export the chats you want to keep.

NooK+ has not been audited by an independent company. Read the code, check it, and tell us what you find.

## When does NooK+ send an SMS?

- Your messages, when you press send and are not both connected to the relay.
- After you confirm: an SMS that asks your partner's NooK+ to connect, for a call or a waiting file. If you start automatic call back, each attempt may need one.
- Receipts, if your partner has asked for them or you have both switched on "seen".

SMS cost what your operator charges.

## Build it yourself

You need a current Android Studio and the Android SDK 36. Keys and passwords are not in the code: the build reads them from environment variables.

| Variable | For |
|---|---|
| `NOOK_KEYSTORE_PATH`, `NOOK_KEYSTORE_PASSWORD`, `NOOK_KEY_ALIAS`, `NOOK_KEY_PASSWORD` | signing |
| `SIGNALING_RELAY_URL`, `SIGNALING_RELAY_SECRET_KEY` | your own relay. Without them there are no calls and no files; SMS work. |
| `NOOK_SMTP_…`, `NOOK_EMAIL_…` | optional error mails, debug builds only |

An app signed with another key cannot be installed over the official one.

## Contributing

Bug reports and suggestions are welcome as [issues](https://github.com/redskate/nook/issues). Please never post a password, a key or a private message.

For questions: support@semweb.solutions

## License

[GNU GPL v3](LICENSE). The QR code part contains files of [ZXing](https://github.com/zxing/zxing), Apache License 2.0.

NooK+ is free: it is a gift for whoever might need it.

semweb © 2027 · co-shaped with Claude (Anthropic) · [Keep Android open!](https://keepandroidopen.org/)
