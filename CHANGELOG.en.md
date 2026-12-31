# Changelog

Notable changes to **CSQTT** (SanityProtocol's build). · Русский: [CHANGELOG.md](CHANGELOG.md)

## [2.6.1] — 2026-12-31

### New

- **«Раздать VPN» (Share VPN).** A TV, a laptop or another phone joins your phone's hotspot and reaches the internet through
  the VPN. Needs Android 13 or newer, no root; set up once. More in the [README](README.en.md#sharing-the-vpn).
- **Proxy only.** If another app runs the VPN on your phone, CSQTT can give it a spare way out: a SOCKS5 proxy on the phone
  itself. «Настройки» (Settings) → «Только прокси» (Proxy only), with the other app's set-up explained there.
- **The owner's rules.** A server's owner can set routing rules and connection settings for their clients, limit how many
  devices are connected at once, bind a key to its device and let only new apps in. The app marks what the owner set and
  keeps it from being changed; apps older than 2.6.1 do not follow these rules and settings.
- **Backup.** The web panel saves the server to one file: clients, groups, rules and settings. It can put everything back as
  it was, and a lost server can be put together again right in the app: «Создать новый» (Create new) → «Из резервной копии»
  (From a backup). «Экспорт» (Export) files from 2.5 and 2.6.0 work too.
- **Call links at the press of a button.** The app and the web panel make a VK Teams link, a VK link or a Dion
  room themselves.
- **«С сервера» (From the server) where the server cannot be reached directly.** The app gets its call through DNS. For this
  the server answers on port 53 (UDP); to turn it off, in the web panel: «Настройка ссылок» (Link settings) → «Запасной путь через DNS» (Fallback through DNS).
- **A server without a phone.** One command on the VPS installs, updates and removes the server —
  [how to do it](README.en.md#without-a-phone).
- **Docker and back.** A running server moves into Docker or out of it; its users and links stay.
- **A name and a certificate.** A server can have a name of its own («⋮» → «Переименовать», Rename), and its web panel your
  own certificate.
- **Managing the server with the VPN on.** SSH and the web panel open through the VPN itself. The server's VK and Dion accounts
  can be set up when its panel is closed from outside too, and the phone's Dion account moves to the server with a button.
- New setting «Подключаться после перезагрузки» (Connect after a restart): csqtt connects by itself after the phone restarts, if it was connected before. Off by default.

### Fixed

- The quick settings tile on Samsung phones. If it stays grey after the update, restart the phone.
- The web panel takes its own backups with more than about 44 keys again.
- Long routing rules from the server take effect whole (needs the 2.6.1 app and server), and rules no longer switch off when
  the connection is slow to come up.
- The server's proxy works in Docker and beside a full-tunnel VPN on the same machine.
- A server update no longer breaks off on a phone with slow internet: the server downloads the program itself.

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
