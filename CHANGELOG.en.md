# Changelog

Notable changes to **CSQTT** (SanityProtocol's build). · Русский: [CHANGELOG.md](CHANGELOG.md)

## [2.6.0] — 2026-12-17

This repository's first release: the Android app, the server with its own web panel, and installing the server from the
app — based on [amurcanov's csqtt 2.5.0](https://github.com/amurcanov/csqtt). The [README](README.en.md) says what they
do.

- **«Защита от сканеров» (scanner protection) is on from the start.** A 2.6.0 server does not answer anyone who fails
  its check — scanners and older apps. On a server with its own web panel both its switches, «Проверка по DTLS» (DTLS
  check) and «Только DTLS» (DTLS only), are on for a new one and after an update; to let older apps connect, switch
  both off in the panel. On swgPanel they are on for new servers.
- **The app installs beside amurcanov's app** and does not replace it. It updates SanityProtocol's 2.5.3 build and keeps
  its settings; 2.5.3 itself will not announce the new version — install 2.6.0 by hand.
