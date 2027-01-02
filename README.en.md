[Русский](README.md) | **English**&emsp;&emsp;&emsp;[Telegram channel](https://t.me/swgPanel)

<p align="center"><code>2.6.1</code></p>

<!-- WHATS-NEW:START -->
> **What's new in 2.6.1** — [full changelog](CHANGELOG.en.md)
> - **«Раздать VPN» (Share VPN):** a TV, a laptop or another phone reaches the internet through your phone's VPN.
> - **The owner's rules and backup:** a server's owner sets rules and settings for their clients, and a lost server is put together again from one file.
> - **Easier calls:** a VK Teams link, a VK link or a Dion room with one button, and «С сервера» (From the server) works where the server cannot be reached directly.
> - New setting «Подключаться после перезагрузки» (Connect after a restart): csqtt connects by itself after the phone restarts, if it was connected before. Off by default.
<!-- WHATS-NEW:END -->

# CSQTT

A VPN that hides its traffic in a call. The phone joins a call, and the traffic goes through the call's servers to your
own server, looking like the call's encrypted video.

This is SanityProtocol's build, based on [amurcanov's CSQTT](https://github.com/amurcanov/csqtt). The licence is
non-commercial — see [Licence](#licence).

The app and the server panel speak Russian; their words are quoted below as they appear, with a translation.

## What it is

- **An Android app**, Android 8.0 or newer: connections from a link, a QR code or a subscription; routes — which apps and
  sites go around the tunnel.
- **A Linux server** with its own web panel: passwords for the people you share it with, their links and QR codes,
  subscriptions, messages to the app, scanner protection.
- **Installing the server from the app:** over SSH, onto your VPS. The app installs, updates, repairs and removes the
  server.

## Your own server

You need a VPS you can log in to over SSH (root or sudo): Debian 11+, Ubuntu 20.04+, AlmaLinux, Rocky or RHEL 8+, or
Fedora 40+, on x86_64, ARM64 or ARMv7. For «На swgPanel»: Debian 11+ or Ubuntu 20.04+ on x86_64 or ARM64.

1. In the app: «Добавить профиль» (Add profile) → «Установить свой сервер» (Install your own server) → «Добавить VPS»
   (Add VPS) — its address and SSH login.
2. The app checks what the VPS already has and offers what can be done.
3. «Создать новый» (Create new), then how:
   - **«Отдельно»** (on its own) — a CSQTT server with its own web panel;
   - **«На swgPanel»** (on swgPanel) — a CSQTT server in [swgPanel](https://github.com/SanityProtocol/swg-panel). If
     the VPS has no swgPanel yet, the app installs it first.

The connection's profile appears in the app by itself. If the VPS already runs CSQTT, it can be updated, and a new
server goes beside it on free ports.

No Android phone? Install [swgPanel](https://github.com/SanityProtocol/swg-panel) and create a CSQTT server in it.
Or install a separate server with a command:

### Without a phone

Sign in to the VPS over SSH and run:

```bash
sudo bash -c "$(curl -fsSL https://github.com/SanityProtocol/csqtt/releases/latest/download/bootstrap.sh)" -- install
```

The command checks the server, shows what will be installed and asks before it starts; it speaks Russian. At the end it prints
the web panel's address, login, password and your link; to see them again, run the same command again. Add people in the web
panel.

- Update: the same command with `update` instead of `install`. Users and settings are kept.
- Move into Docker or back: `convert`. Users and links are kept; the app can do it too.
- Your own certificate for the web panel: `cert --cert /path/fullchain.pem --key /path/privkey.pem`. The panel takes it from the
  files and picks up every renewal by itself; the app can do it too. To see the
  certificate it uses now: `cert`. To stop using your own files: `cert --off`.
- Remove: `uninstall`. Everything goes: the server, its users, passwords and settings.
- No questions: `-y`. Your own ports and address: `--port`, `--web-port`, `--address`.

Signed in as root, you do not need `sudo`; if `curl` is missing, `apt install curl`. The VPS must reach github.com; if it cannot,
install the server from the app. It is the same server the app installs: the app finds, updates and removes it.

**«Защита от сканеров»** (scanner protection): the server does not answer anyone who fails its check — scanners and
older apps. On an «Отдельно» server both its switches, «Только приложения с проверкой» (only apps that pass the
check) and «Без WRAP» (no WRAP), are on — on a new one and after an update from the app; to let older apps connect,
switch both off in the server's web panel. On swgPanel they are on for new servers and are switched in swgPanel itself.

The exception is port 53 (UDP). While «С сервера» (from the server) is chosen in «Настройка ссылок» (Link settings) and
«Запасной путь через DNS» (backup way through DNS) is on, the server answers DNS requests about its own name there,
whoever sends them. It gives a call only to someone who has a password.

### Backup

In the server's web panel: «Настройки» (Settings) → «Резервная копия» (Backup) → «Сохранить копию» (Save a copy). The file
holds the clients, groups, rules, messages and settings. Keep it somewhere other than the server.

- **With a password,** the VK and Dion sign-ins go in too, and the panel's certificate if the server made it itself. A
  forgotten password cannot be recovered.
- **Without a password,** anyone who gets the file can open it and has every client's access.

While it has clients, the server also keeps a copy of its own every day, the last seven of them. They do not help when the server itself is lost.

**I broke something.** «Восстановить из копии» (Restore from a copy) → a copy on the server or a file. The panel shows who
goes, who comes back and what changes, and only then asks for the panel's password. Changed your mind? «Вернуть как было»
(Put it back).

**The server is gone, the new one has the same address.** The easiest way is in the app: «Сервер» (Server) → «Создать новый»
(Create new) → «Из резервной копии» (From a backup). The ports and the domain are filled in from the file, and the new server
starts with everybody already on it. The same through the web panel:

1. Install the server again with the ports it had: in the app, or with the command and `install --port … --web-port …`. If
   it had a domain, name it: in the app, or with `--address`. If you do not remember the ports, the panel names them once
   you choose the file.
2. Sign in to the new panel with its own password and restore the copy. The old links work again. If the copy has no password,
   the app may ask clients to check the subscription's certificate.

**The new server has another address.** If the links lead to a domain, point it at the new server first, then do the same. If
they lead to an IP address, do the same and give clients new links from «Клиенты» (Clients).

A file from 2.5 or 2.6.0 («Экспорт») works too: the panel says what it lacks. It does not name the panel's port, and for older
apps to connect to a new server, switch off both switches of «Защита от сканеров». «Добавить к имеющимся» (Add to what is here)
takes from a copy only those the server does not have. swgPanel has a backup of its own.

**Putting the server back to 2.6.1 or older?** Save a copy first: the older version deletes the keys whose term is
over as soon as it starts.

## Connecting

The server's owner gives you a `csqtt://` link or a QR code — from the server's web panel or from a swgPanel
subscription page. In the app: «Профили» (Profiles) → «Добавить профиль» (Add profile) → «QR-код» (QR code), «Из
буфера» (from the clipboard), «Вручную» (by hand) or «По подписке» (subscription — a whole list of connections that
keeps itself up to date).

How the phone joins calls is chosen in the «Туннель» (Tunnel) tab, under «Звонки» (Calls):

- **«Свой звонок»** (own call) — the phone makes a call and joins it itself. No links needed. Right for most people.
- **«По ссылкам»** (by links) — the phone joins calls by links; the links come from the server or are your own.
- **«С сервера»** (from the server) — the server hands out the calls; no account sign-in on the phone.

To have CSQTT connect by itself after the phone restarts, if it was connected before, turn on «Настройки» (Settings) →
«Подключаться после перезагрузки» (Connect after a restart). If the phone does not let apps start by themselves, turn on
autostart for CSQTT in the phone's settings; otherwise it connects when you open it.

A Linux or Windows computer connects to a CSQTT server with
[csq-socks](https://github.com/SanityProtocol/csq-socks), from the command line.

## Sharing the VPN

A TV, a laptop or another phone joins your phone's hotspot, and its internet goes through the VPN. Nothing has to be set
up on it. The phone needs Android 13 or newer; no root.

- **Set up once.** Tap the hotspot icon on «Главная» (Home) and go through three steps: developer options, wireless
  debugging and a 6-digit code. The phone has to be on a Wi-Fi network for this. CSQTT then checks whether sharing works
  on this phone; some phones do not allow it.
- **Every day.** A tap on the icon turns sharing on and off; a long press opens the QR code and the network's name and
  password. If the phone does not let apps turn the hotspot on, CSQTT asks you to do it. With sharing set up and the VPN
  on, a hotspot you turn on in the phone's settings shares the VPN too. If the phone sends it past the VPN, CSQTT warns
  you: turn it off and on again. On OnePlus, OPPO and realme phones CSQTT may sometimes ask you to turn on wireless
  debugging; it shows there how to let it do this itself. If CSQTT cannot turn the hotspot off itself after the screen was
  locked, set “Default USB configuration” in the developer options to “Charging only” or “No data transfer”.
- **A computer on a cable** goes through the VPN too: turn on USB tethering in the phone's settings or in CSQTT (long press
  on the icon → «Компьютер по кабелю», Computer on a cable). If the computer was there before the VPN, CSQTT brings
  it into the VPN itself: its internet stops for a few seconds. If that does not work, CSQTT says what to do. Not every Mac
  can take a phone's internet over a cable.
- **After a restart** the phone has to join a known Wi-Fi network once. Some phones turn wireless debugging off then:
  CSQTT asks you to turn it on again, with no code this time.
- **In the car.** Sharing goes on when you plug in a cable. But on some phones, while it is plugged in, you have to turn
  the hotspot on and off in the phone's settings. Turn the VPN on before you plug in the cable.
- **USB debugging stays on:** sharing does not work without it. A new computer can connect to the phone only with your
  permission. If you stop using sharing, turn it off in the phone's settings.
- **If CSQTT closes while sharing,** the hotspot may stay on, and its devices then reach the internet without the VPN.
  CSQTT warns you once it is running again; it does not turn the hotspot off by itself. If you stopped CSQTT in the
  phone's settings (Force stop), there is no warning until you open it: turn the hotspot off yourself.
- **«CSQTT: раздача VPN»** (CSQTT: sharing the VPN) in the phone's list of apps is a part of this feature, with no icon and no
  permissions. It is removed when you turn «Раздать VPN» off. If it stays after you delete CSQTT, delete it too.

The icon can be removed: «Настройки» (Settings) → «Раздать VPN» (Share VPN).

## Proxy only: CSQTT beside another VPN

If another app runs the VPN on your phone, CSQTT can give it a spare way out: a SOCKS5 proxy on the phone itself.

1. Turn on «Настройки» (Settings) → «Только прокси» (Proxy only) and connect.
2. In the other app, add a SOCKS5 server with the address, port, login and password from CSQTT's settings. Turn on UDP if there is a switch for it.
3. Put it last in a group that switches over by itself, checked every 5 minutes or less often.
4. Exclude CSQTT from that VPN. "Block connections without VPN" in the phone's settings must be off.

The other app protects the phone: while it is off, apps go online without a VPN. SOCKS5 has no password for UDP: a hostile app on the same phone can spoil a call or video and send its own data through your tunnel, but it cannot read yours.

## Updates

The app checks for a new version by itself («Настройки» → «Обновления», Settings → Updates) and offers it. «Обновить»
(Update) downloads and installs it; nothing is downloaded without that tap. On Android 8–11 one more window of Android's
confirms the installation. CSQTT closes for a few seconds, and the VPN, if it was on, comes back by itself. «Раздать VPN»
(Share VPN) has to be switched on again after an update.

The server is updated from the app: «Обновить» (Update) on its card in the «Сервер» tab installs the version
that came with the app. Without a phone, use [the command on the server](#without-a-phone). A server on swgPanel is updated by swgPanel.

## Building from source

Everything builds in pinned Docker images, as in CI:

```bash
docker build -t csqtt-ci-server -f ci/Dockerfile.server ci
docker build -t csqtt-ci-android -f ci/Dockerfile.android ci
for a in amd64 arm64 armv7; do ci/build-server.sh . "$a" out/cores; done
python3 ci/provenance.py . out/cores "$(git rev-parse HEAD)"
ci/build-apk.sh . out/cores out/apk      # unsigned APKs
ci/test.sh . app                         # tests: server, client, app, deploy, bundle
```

## Licence

**PolyForm Noncommercial 1.0.0** ([LICENSE](LICENSE)): non-commercial use only. Commercial use needs a separate written
licence from amurcanov.

CSQTT was created by amurcanov — [github.com/amurcanov/csqtt](https://github.com/amurcanov/csqtt). This repository is a
derivative work: its changes are © 2026 SanityProtocol, under the same licence and with the same notices
([NOTICE](NOTICE)). The DPI bypass's packet split is ported from [Gooby](https://github.com/Endlad2/Gooby) (Apache 2.0), the icons
are [Lucide](https://lucide.dev)'s (ISC and MIT), the HTTPS client is [primp](https://github.com/deedy5/primp) with its forks of
reqwest, hyper, hyper-util, hyper-rustls, h2, rustls and tokio-rustls, and the core's network stack is
[netstack-smoltcp](https://github.com/cavivie/netstack-smoltcp) (these under MIT), and the server panel's QR codes are drawn by
[qrcode-generator](https://github.com/kazuhikoarase/qrcode-generator) (MIT); their licences are in `app/src/main/assets/licenses/`,
listed in [NOTICE](NOTICE). Every third-party library of the app and the server is listed with its licence in
[THIRD-PARTY.txt](app/src/main/assets/THIRD-PARTY.txt); the Alpine packages of the Docker image with their licences, and the
sources of those under the GPL, the LGPL and the MPL, are beside the image in each release (`csqtt-rootfs-THIRD-PARTY.txt`,
`csqtt-rootfs-sources.tar.gz`).

## Links

- [Releases](https://github.com/SanityProtocol/csqtt/releases) — the app and the servers
- [Issues](https://github.com/SanityProtocol/csqtt/issues) — report a problem
- [swgPanel](https://github.com/SanityProtocol/swg-panel) — a panel for your own VPN: WireGuard, AmneziaWG, CSQTT and
  more, on one server or several
- [csq-socks](https://github.com/SanityProtocol/csq-socks) — CSQTT on a Linux or Windows computer
