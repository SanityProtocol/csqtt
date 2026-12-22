**Русский** | [English](README.en.md)&emsp;&emsp;&emsp;[Telegram канал](https://t.me/swgPanel)

<p align="center"><code>2.6.0</code></p>

<!-- WHATS-NEW:START -->
> **Что нового в 2.6.0** — [полный список изменений](CHANGELOG.md)
> - **Первый выпуск этого репозитория:** приложение для Android, сервер со своей веб-панелью и установка сервера из приложения, на основе csqtt 2.5.0 от amurcanov.
> - **«Защита от сканеров» включена сразу:** сервер 2.6.0 со своей веб-панелью — новый или обновлённый — не отвечает старым приложениям, пока в панели не выключить её переключатели.
<!-- WHATS-NEW:END -->

# CSQTT

VPN, который прячет трафик в звонок. Телефон входит в звонок, а трафик идёт через серверы звонка к вашему серверу
и выглядит как зашифрованное видео звонка.

Это сборка SanityProtocol, основанная на [CSQTT от amurcanov](https://github.com/amurcanov/csqtt). Лицензия
некоммерческая — подробнее в разделе [Лицензия](#лицензия).

## Что входит

- **Приложение для Android** 8.0 и новее: подключения по ссылке, QR-коду или подписке, маршруты — какие
  приложения и сайты идут мимо туннеля.
- **Сервер для Linux** со своей веб-панелью: пароли для участников, их ссылки и QR-коды, подписки, сообщения
  в приложение, «Защита от сканеров».
- **Установка сервера из приложения:** по SSH на ваш VPS. Приложение ставит, обновляет, чинит и удаляет сервер.

## Свой сервер

Нужен VPS с входом по SSH (root или sudo): Debian 11+, Ubuntu 20.04+, AlmaLinux, Rocky или RHEL 8+ или Fedora 40+,
процессор x86_64, ARM64 или ARMv7. Для «На swgPanel» — Debian 11+ или Ubuntu 20.04+ на x86_64 или ARM64.

1. В приложении: «Добавить профиль» → «Установить свой сервер» → «Добавить VPS» — адрес и доступ по SSH.
2. Приложение проверит, что на VPS уже есть, и предложит действия.
3. «Создать новый» и способ:
   - **«Отдельно»** — сервер CSQTT со своей веб-панелью;
   - **«На swgPanel»** — сервер CSQTT в панели [swgPanel](https://github.com/SanityProtocol/swg-panel). Если её на VPS
     ещё нет, приложение сначала установит её.

Профиль для подключения появится в приложении сам. Если на VPS уже работает CSQTT, его можно обновить, а новый сервер
встанет рядом на свободных портах.

Нет телефона на Android — установите [swgPanel](https://github.com/SanityProtocol/swg-panel) и создайте сервер CSQTT
в ней.

**«Защита от сканеров»:** сервер не отвечает тем, кто не прошёл проверку, — сканерам и старым приложениям. На сервере
«Отдельно» оба её переключателя, «Проверка по DTLS» и «Только DTLS», включены — и у нового, и после обновления из
приложения; чтобы подключались старые приложения, выключите оба в веб-панели сервера. На swgPanel они включены у новых
серверов и переключаются в самой swgPanel.

## Подключиться

Ссылку `csqtt://` или QR-код даёт владелец сервера — из веб-панели сервера или со страницы подписки swgPanel.
В приложении: «Профили» → «Добавить профиль» → «QR-код», «Из буфера», «Вручную» или «По подписке» (подписка — весь
список подключений, он обновляется сам).

Как телефон входит в звонки, выбирается во вкладке «Туннель», в «Звонки»:

- **Свой звонок** — телефон сам создаёт звонок и сам входит в него. Ссылки не нужны. Подходит большинству.
- **По ссылкам** — телефон входит в звонки по ссылкам; ссылки — с сервера или ваши.
- **С сервера** — звонки раздаёт сервер, входить в аккаунт на телефоне не нужно.

Компьютер с Linux или Windows подключается к серверу CSQTT через
[csq-socks](https://github.com/SanityProtocol/csq-socks) — из командной строки.

## Обновления

Приложение само проверяет, не вышла ли новая версия, и предлагает страницу выпуска («Настройки» → «Обновления»).
Сервер обновляется из приложения: «Обновить» на его карточке во вкладке «Сервер» ставит версию, которая пришла
с приложением. Сервер на swgPanel обновляет swgPanel.

## Сборка из исходников

Всё собирается в закреплённых образах Docker, как в CI:

```bash
docker build -t csqtt-ci-server -f ci/Dockerfile.server ci
docker build -t csqtt-ci-android -f ci/Dockerfile.android ci
for a in amd64 arm64 armv7; do ci/build-server.sh . "$a" out/cores; done
python3 ci/provenance.py . out/cores "$(git rev-parse HEAD)"
ci/build-apk.sh . out/cores out/apk      # APK без подписи
ci/test.sh . app                         # тесты: server, client, app, deploy, bundle
```

## Лицензия

**PolyForm Noncommercial 1.0.0** ([LICENSE](LICENSE)): только некоммерческое использование. Для коммерческого нужна
отдельная письменная лицензия от amurcanov.

CSQTT создал amurcanov — [github.com/amurcanov/csqtt](https://github.com/amurcanov/csqtt). Этот репозиторий —
производная работа: изменения © 2026 SanityProtocol, под той же лицензией и с теми же уведомлениями
([NOTICE](NOTICE)). Разделение пакетов для обхода DPI перенесено из [Gooby](https://github.com/Endlad2/Gooby) (Apache 2.0), значки —
[Lucide](https://lucide.dev) (ISC и MIT), HTTPS-клиент — [primp](https://github.com/deedy5/primp) с его ответвлениями reqwest,
hyper, hyper-util, hyper-rustls, h2, rustls и tokio-rustls, сетевой стек ядра — [netstack-smoltcp](https://github.com/cavivie/netstack-smoltcp)
(эти — по MIT), QR-коды панели сервера рисует [qrcode-generator](https://github.com/kazuhikoarase/qrcode-generator) (MIT); их
лицензии лежат в `app/src/main/assets/licenses/`, перечень — в [NOTICE](NOTICE). Все сторонние библиотеки приложения и сервера
с их лицензиями собраны в [THIRD-PARTY.txt](app/src/main/assets/THIRD-PARTY.txt); пакеты Alpine в образе для Docker с их
лицензиями и исходники тех из них, что под GPL, LGPL и MPL, лежат рядом с образом в каждом выпуске
(`csqtt-rootfs-THIRD-PARTY.txt`, `csqtt-rootfs-sources.tar.gz`).

## Ссылки

- [Выпуски](https://github.com/SanityProtocol/csqtt/releases) — приложение и серверы
- [Задачи](https://github.com/SanityProtocol/csqtt/issues) — сообщить об ошибке
- [swgPanel](https://github.com/SanityProtocol/swg-panel) — панель для своего VPN: WireGuard, AmneziaWG, CSQTT
  и другие на одном или нескольких серверах
- [csq-socks](https://github.com/SanityProtocol/csq-socks) — CSQTT на компьютере с Linux или Windows
