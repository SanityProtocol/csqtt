#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 SanityProtocol
# SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
#
# A csqtt server installed, updated, moved between Docker and systemd, and removed from the server itself, with no phone (csqtt 2.6.1 item 9):
#   sudo bash -c "$(curl -fsSL https://github.com/SanityProtocol/csqtt/releases/latest/download/bootstrap.sh)" -- install
#   … -- update | convert | uninstall | cert
# It drives the app's own engine (deploy-bundle/): inspect.sh reads the box, this script writes the plan the app would write,
# run.sh does every change. So the server is the app's in every way, and the app finds, updates and removes it.
# This file is a template: ci/build-bootstrap.sh stamps the version and the sha256 of the files it fetches (marker.sh + run.sh is
# over the 128 KiB one argument of `bash -c` may hold, so they cannot be in here). CSQTT_BASE takes them from elsewhere (a
# mirror, file:///dir); the sha256 hold either way.
# The app's rules that stand here a second time — judge(), older(), the plans' keys — are held to the engine's by OneLinerTest.
set -u
export LC_ALL=C
PATH=/usr/sbin:/usr/bin:/sbin:/bin:$PATH
VERSION='@VERSION@'
SHA_RUN='@SHA_RUN@' SHA_INSPECT='@SHA_INSPECT@'
SHA_AMD64='@SHA_AMD64@' SHA_ARM64='@SHA_ARM64@' SHA_ARMV7='@SHA_ARMV7@'
SHA_FS_AMD64='@SHA_FS_AMD64@' SHA_FS_ARM64='@SHA_FS_ARM64@' SHA_FS_ARMV7='@SHA_FS_ARMV7@'
URL=https://github.com/SanityProtocol/csqtt/releases
BASE=${CSQTT_BASE:-$URL/download/v$VERSION}
STATE=/var/lib/sanityprotocol/csqtt RUNS=/var/lib/sanityprotocol/csqtt-deploy ROOT=/opt/sanityprotocol/csqtt LOCK=/run/sanity-csqtt-deploy.lock
BUSY='На сервере уже идёт другая установка (например, из приложения). Дождитесь её конца и повторите'
YES=0 PORT='' WEB='' ADDRESS='' CERT='' KEY='' OFF=0 T='' KIND='' CAUSE='' ARCH='' CORE_SHA='' FS_SHA=''

say() { printf '%s\n' "$*"; }
die() { printf '✗ %s\n' "$*" >&2; exit 1; }
again() { say "sudo bash -c \"\$(curl -fsSL $URL/latest/download/bootstrap.sh)\" -- $1"; }

# a question: the answer, or the default given; asked only of a terminal on stdin (main refuses to go on without one or -y), so
# a script piped into sudo-rs, which runs it in the terminal's background, never stops on a read
ask() {
	[ $YES = 0 ] || { REPLY=$2; return 0; }
	printf '%s ' "$1"
	read -r REPLY || die "Ответа нет: ничего не изменено"
	REPLY=${REPLY:-$2}
}
yes_no() { ask "$1" "$2"; case $REPLY in [Yy]* | Д* | д*) return 0 ;; *) return 1 ;; esac; }

fetch() {  # fetch <release file> <sha256> <where>
	curl -fsSL --retry 2 --connect-timeout 15 -o "$3" "$BASE/$1" || die "Не скачался $1 с GitHub. Проверьте доступ сервера к github.com; если он закрыт, установите сервер из приложения: оно передаёт файлы по SSH"
	[ "$(sha256sum "$3" | cut -d' ' -f1)" = "$2" ] || die "$1 скачан с повреждением. Запустите команду ещё раз"
}
arch() {  # the box's build of the release: its name, and the sha256 of its core and of its image's root filesystem
	case $(uname -m) in
	x86_64) ARCH=amd64 CORE_SHA=$SHA_AMD64 FS_SHA=$SHA_FS_AMD64 ;; aarch64) ARCH=arm64 CORE_SHA=$SHA_ARM64 FS_SHA=$SHA_FS_ARM64 ;;
	armv7l) ARCH=armv7 CORE_SHA=$SHA_ARMV7 FS_SHA=$SHA_FS_ARMV7 ;;
	*) die "Процессор $(uname -m) не поддерживается: нужен x86_64, ARM64 или ARMv7" ;;
	esac
}
fetch_core() {
	arch
	say "Скачиваю сервер $VERSION…"
	fetch "csqtt-linux-$ARCH" "$CORE_SHA" "$T/up/core"
}

# judge <seed> <UDP port or ''> <panel port or ''> (stdin: inspect.sh's report): what the app's PreflightRules and Proposer make of
# it. `stop|<finding>|<detail>` for each thing that refuses the box, `bad|<port>` for a port asked for that cannot be, and
# the new instance's iface=, subnet=, slot=, udp=, web=
judge() {
	awk -F'|' -v seed="$1" -v udp="$2" -v web="$3" '
	function num(a, p) {split(a, p, "."); return ((p[1] * 256 + p[2]) * 256 + p[3]) * 256 + p[4]}
	function size(l, d) {d = 1; for (; l < 32; l++) d *= 2; return d}
	function same(a, b, l, d) {d = size(l); return int(a / d) == int(b / d)}
	function stop(name, detail) {print "stop|" name "|" detail}
	function taken(cidr, main, c, l, a) {
		if (cidr !~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+(\/[0-9]+)?$/) return
		split(cidr, c, "/"); l = (c[2] == "") ? 32 : c[2] + 0; a = num(c[1]); nets++
		net[nets] = a; len[nets] = (l < 24) ? l : 24
		# a main-table route over a whole private range (run.sh run_recheck and Proposer.Taken.broad have the same rule)
		broad[nets] = main && (l <= 8 && same(a, num("10.0.0.0"), l) || l <= 12 && same(a, num("172.16.0.0"), l) || l <= 16 && same(a, num("192.168.0.0"), l))
	}
	function flags(v, w, i, k, f, x) {
		k = split(v, w, " ")
		for (i = 1; i <= k; i++) {
			f = w[i]; x = w[i + 1]
			if (f ~ /=/) {x = f; sub(/^[^=]*=/, "", x); sub(/=.*/, "", f)}
			if (f == "--iface") iface[x] = 1
			else if (f == "--instance-slot") slot[x] = 1
			else if (f == "--tun-addr") taken(x, 0)
			else if (f == "--listen" || f == "--web-port") {sub(/.*:/, "", x); port[x + 0] = 1}
		}
	}
	function hit(s, l, all, i) {
		for (i = 1; i <= nets; i++) if ((all || !broad[i]) && (l == 24 || len[i] <= 16) && same(s, net[i], (len[i] < l) ? len[i] : l)) return 1
		return 0
	}
	function block(a, b, all, i, c) {
		if (hit(num(a "." b ".0.0"), 16, all)) return ""
		for (i = 0; i < 256; i++) {c = (a == 10) ? i : (i + 77) % 256; if (!hit(num(a "." b "." c ".0"), 24, all)) return a "." b "." c ".0/24"}
		return ""
	}
	function subnet(all, i, b, r) {
		for (i = 0; i < 256; i++) {b = (i + 77) % 256; if (b != 66 && (r = block(10, b, all)) != "") return r}
		for (b = 16; b < 32; b++) if ((r = block(172, b, all)) != "") return r
		return block(192, 168, all)
	}
	# what is listened on or claimed, and the ports of swgPanel (Proposer.SWG_PORTS); the family ports are never drawn, only taken when asked for
	function family(p) {return p == 46000 || p >= 46002 && p <= 46004 || p == 46100 || p == 46102}
	function busy(p) {return (p in port) || p >= 42821 && p <= 42899 || p == 51820 || p >= 56000 && p <= 56009}
	function pick(want, other, p) {
		if (want != "") {if (want !~ /^[0-9]+$/ || want + 0 < 1024 || want + 0 > 65535 || busy(want + 0) || want + 0 == other) print "bad|" want; return want + 0}
		do p = 40000 + int(rand() * 20000); while (busy(p) || family(p) || p == other)
		return p
	}
	{delete v; for (i = 3; i <= NF; i++) {k = $i; sub(/=.*/, "", k); v[k] = substr($i, length(k) + 2)}}
	$1 == "CSQTT_PRE" {for (k in v) f[$2, k] = v[k]}
	$1 == "CSQTT_INV" {
		flags(v["flags"]); flags(v["kept_flags"]); flags(v["docker_flags"])
		if ($2 == "tun") iface[v["name"]] = 1
		if ($2 == "addr") {iface[v["dev"]] = 1; taken(v["cidr"], 0)}
		if ($2 == "route") taken(v["dst"], v["table"] == "main")
		if ($2 == "listen") port[v["port"] + 0] = 1
	}
	END {
		srand(seed)
		if (f["priv", "uid"] != "0") stop("NOT_ROOT")
		id = f["os", "id"]; split(f["os", "version"], o, "."); old = 0
		if (id == "debian" || id == "raspbian") old = f["os", "version"] != "" && o[1] + 0 < 11
		else if (id == "ubuntu") old = o[1] + 0 < 20 || o[1] + 0 == 20 && o[2] + 0 < 4
		else if (id ~ /^(almalinux|rocky|rhel|ol|centos)$/) old = o[1] + 0 < 8
		else if (id == "fedora") old = o[1] + 0 < 40
		else old = id !~ /^(arch|manjaro|endeavouros)$/ && (" " f["os", "like"] " ") !~ / arch /
		if (id == "") stop("OS_UNKNOWN"); else if (old) stop("OS_UNSUPPORTED", f["os", "name"])
		if (f["init", "systemd"] != "1") stop("NO_SYSTEMD"); else if (f["init", "systemd_run"] != "1") stop("NO_SYSTEMD_RUN")
		if (f["declarative", "kind"] != "" || f["declarative", "etc_ro"] == "1") stop("DECLARATIVE")
		if (f["arch", "machine"] !~ /^(x86_64|aarch64|armv7l)$/) stop("ARCH_UNSUPPORTED", f["arch", "machine"])
		if (f["virt", "wsl"] == "1") stop("NOT_A_VPS")
		if (f["tun", "dev"] != "1") stop("TUN_DEVICE_MISSING"); else if (f["tun", "probe"] == "failed") stop("NO_TUN", f["tun", "error"])
		if (f["nat", "probe"] == "failed") stop("NO_NAT", f["nat", "error"])
		if (f["forwarding", "ipv4"] != "1" && f["forwarding", "writable"] != "1") stop("FORWARDING_LOCKED")
		if (f["ipv4", "dev"] == "") stop("NO_IPV4")
		if (f["ipv4", "dev"] ~ /^br-/) stop("UPLINK_LIKE_DOCKER_BRIDGE", f["ipv4", "dev"])
		drop = f["firewall", "nft_drop"]; sub(/[, ]+$/, "", drop); if (drop != "") stop("FORWARD_DROPPED_BY_NFT", drop)
		if (f["firewall", "mixed"] == "1") stop("MIXED_IPTABLES")
		room = f["disk", "varlib_kb"]; if (room == "" || f["disk", "opt_kb"] != "" && f["disk", "opt_kb"] + 0 < room + 0) room = f["disk", "opt_kb"]
		if (room != "" && room + 0 < 300000) stop("DISK_LOW", int(room / 1024))
		if (f["rundir", "noexec"] != "") stop("RUNDIR_NOEXEC")
		for (i = 0; ("sqc" i) in iface; i++);
		for (s = 2; s <= 7 && (s in slot); s++);
		if (s > 7) stop("NO_SLOT")
		n = subnet(1); if (n == "") n = subnet(0); if (n == "") stop("NO_SUBNET")
		u = pick(udp, 0); w = pick(web, u)
		print "iface=sqc" i "\nsubnet=" n "\nslot=" s "\nudp=" u "\nweb=" w
	}'
}

why() {  # why <finding> <detail>: a refusal in the user's words
	case $1 in
	NOT_ROOT) say "нужны права root" ;;
	OS_UNKNOWN | OS_UNSUPPORTED) say "система ${2:-неизвестна} не поддерживается: нужны Debian 11+, Ubuntu 20.04+, AlmaLinux, Rocky или RHEL 8+ или Fedora 40+" ;;
	NO_SYSTEMD | NO_SYSTEMD_RUN) say "нет systemd: сервер работает как его служба" ;;
	DECLARATIVE) say "системные файлы здесь только для чтения (NixOS или похожая система)" ;;
	ARCH_UNSUPPORTED) say "процессор $2 не поддерживается" ;;
	NOT_A_VPS) say "это WSL, а не сервер" ;;
	TUN_DEVICE_MISSING) say "нет /dev/net/tun: выполните «modprobe tun» или включите TUN/TAP в панели хостера" ;;
	NO_TUN) say "TUN не создаётся: попросите хостера включить TUN/TAP" ;;
	NO_NAT) say "NAT не работает: попросите хостера включить его (iptable_nat, xt_TCPMSS)" ;;
	FORWARDING_LOCKED) say "хостер запрещает пересылку пакетов (net.ipv4.ip_forward)" ;;
	NO_IPV4) say "нет выхода в интернет по IPv4" ;;
	UPLINK_LIKE_DOCKER_BRIDGE) say "сетевой интерфейс назван $2, как сеть Docker: сервер не выпустит через него клиентов" ;;
	FORWARD_DROPPED_BY_NFT) say "файрвол nftables запрещает пересылку: таблицы $2" ;;
	MIXED_IPTABLES) say "правила есть и в iptables-legacy, и в iptables-nft: оставьте что-то одно" ;;
	DISK_LOW) say "мало места на диске: свободно $2 МБ, нужно 300" ;;
	RUNDIR_NOEXEC) say "/opt смонтирован с noexec: программы оттуда не запускаются" ;;
	NO_SLOT) say "здесь уже 6 серверов CSQTT, больше не поддерживается" ;;
	NO_SUBNET) say "все частные подсети /24 на сервере заняты" ;;
	*) say "$1 $2" ;;
	esac
}

inspect() {
	say "Проверяю сервер…"
	fetch csqtt-inspect.sh "$SHA_INSPECT" "$T/inspect.sh"
	sh "$T/inspect.sh" >"$T/report" 2>/dev/null
	grep -q '^CSQTT_END|' "$T/report" || die "Проверка сервера прервалась. Запустите команду ещё раз"
	judge "$(od -An -N3 -tu4 /dev/urandom | tr -d ' ')" "$PORT" "$WEB" <"$T/report" >"$T/judged"
}
stops() {  # stops <findings, as a pattern>: ends here when one of them refuses the box
	grep -E "^stop\|($1)\|" "$T/judged" >"$T/stops" || return 0
	while IFS='|' read -r _ st_name st_detail; do printf '✗ %s\n' "$(why "$st_name" "$(plain "$st_detail")")" >&2; done <"$T/stops"
	die "Ничего не изменено"
}
judged() { sed -n "s/^$1=//p" "$T/judged"; }
plain() { printf '%s\n' "$1" | sed 's/%7C/|/g; s/%0D//g; s/%0A/ /g; s/%25/%/g'; }  # a field of the engine's line protocol

# ── the engine's runs ───────────────────────────────────────────────────────────────────────────────────────────────
engine() { sh "$T/up/run.sh" "$@"; }

# run_plan: starts the run $T/up holds and follows it until its unit has ended (run.sh calls the box busy until then); its
# result in KIND and CAUSE. Ctrl-C asks the run to stop, and it undoes itself or says the switch has begun
run_plan() {
	rp_id=$(date -u +%Y%m%d%H%M%S)-$(od -An -N2 -tx1 /dev/urandom | tr -d ' \n')
	rp_out=$(engine start "$rp_id" "$T/up")
	case $rp_out in
	*'CSQTT_START|started|'*) ;;
	*'CSQTT_START|busy|'*) die "$BUSY" ;;
	*) die "Не запустилось: $(plain "$rp_out")" ;;
	esac
	KIND='' CAUSE='' rp_part='' rp_beat=''
	trap run_cancel INT
	exec 3<"$RUNS/$rp_id/log"
	while :; do
		rp_state=$(systemctl is-active "sanity-csqtt-deploy-$rp_id" 2>/dev/null)
		while IFS= read -r rp_line <&3; do
			rp_line=$rp_part$rp_line rp_part=''
			follow_line
		done
		rp_part=$rp_part$rp_line
		# (an empty answer is Ctrl-C having ended systemctl too)
		case $rp_state in inactive | failed | unknown) break ;; esac
		sleep 1
	done
	exec 3<&-
	trap - INT
	[ -n "$KIND" ] || { KIND=interrupted CAUSE="работа прервалась"; }
}
run_cancel() {
	case $(engine cancel "$rp_id") in
	*'CSQTT_CANCEL|requested|'*) say "Останавливаю…" ;;
	*) say "Останавливать поздно: дождитесь конца" ;;
	esac
}
follow_line() {
	IFS='|' read -r fl_kind fl_1 _ fl_3 _ <<<"$rp_line"
	case $fl_kind in
	CSQTT_PHASE)
		case $fl_1 in
		stage | prepare) say "  подготовка" ;; packages) say "  установка iptables" ;; 'state and unit') say "  файлы и служба" ;; host) say "  сеть и файрвол" ;;
		switch) say "  запуск" ;; verify) say "  проверка" ;; 'roll back') say "  возврат прежнего сервера" ;; recover) say "  завершение прошлой работы" ;;
		stop) say "  остановка" ;; remove) say "  удаление" ;;
		esac ;;
	CSQTT_BEAT) [ "$fl_1" = "$rp_beat" ] || { rp_beat=$fl_1; say "  жду: $(plain "$fl_1")"; } ;;
	CSQTT_RESULT) KIND=$fl_1 CAUSE=$(plain "$fl_3") ;;
	esac
}
run_ok() {  # after run_plan: true when it did what it was asked, else what became of it
	case $KIND in
	ok*) return 0 ;;
	failed-cleaned) if [ "$CAUSE" = cancelled ]; then say "✗ Остановлено, всё как было"; else say "✗ Не получилось, всё как было: $CAUSE"; fi ;;
	failed-rolled-back) say "✗ Не заработало, вернулся прежний сервер: $CAUSE" ;;
	*) say "✗ Не получилось: $CAUSE" ;;
	esac >&2
	return 1
}

# ── the servers here ────────────────────────────────────────────────────────────────────────────────────────────────
# ours: `<id> <what> <version>` for each server of the app's on the box: `server`; `docker`, made by the app; `kept`, removed in the
# app with its users kept; `cut`, an install a reboot cut off; `move`, the app's move of another server cut off, which only the app
# can finish. A state dir with no manifest is another's doing: foreign()
ours() {
	for ou_d in "$STATE"/*/; do
		ou_d=${ou_d%/}
		ou_id=${ou_d##*/}
		[ -f "$ou_d/manifest.json" ] || continue
		ou_rel=$(readlink "$ROOT/$ou_id/current" 2>/dev/null)
		ou_rel=${ou_rel##*/}
		ou_run=$(sed -n 's/.*"run":"\([a-z0-9-]*\)".*/\1/p' "$ou_d/manifest.json")
		ou_what='cut'
		if [ -f "$ou_d/unit.saved" ]; then ou_what=kept
		elif [ -f "$RUNS/$ou_run/log" ] && [ ! -s "$RUNS/$ou_run/result" ]; then
			! grep -qs '^move_role=.' "$RUNS/$ou_run/plan" || ou_what=move
		elif [ -f "$ou_d/docker" ]; then ou_what=docker
		elif grep -qs "^ExecStart=$ROOT/$ou_id/current/csqtt-server " "/etc/systemd/system/sanity-csqtt-$ou_id.service"; then ou_what=server; fi
		say "$ou_id $ou_what ${ou_rel%-*}"
	done
}
moving() { say "Приложение переносило сюда другой сервер (sqc-$1), и перенос прервался. Откройте приложение и нажмите «Продолжить». Ничего не изменено"; }
foreign() {  # the csqtt servers here that this script does not touch, and whose they are
	systemctl list-unit-files --no-legend --plain --type=service 2>/dev/null | awk '{print $1}' | while read -r fo_u; do
		case $fo_u in
		swg-csqtt-*) say "  $fo_u — сервер swgPanel, им управляет её панель" ;;
		csqtt.service | csqtt25.service) say "  $fo_u — сервер CSQTT от amurcanov; перенести его к нам может приложение" ;;
		mrtt*.service) say "  $fo_u — MRTT, другой протокол" ;;
		sanity-csqtt-le.service | sanity-csqtt-deploy-*) ;;
		sanity-csqtt-*.service)
			fo_id=${fo_u#sanity-csqtt-}
			[ -f "$STATE/${fo_id%.service}/manifest.json" ] || say "  $fo_u — сделан вручную, с ним работает приложение" ;;
		esac
	done
}
older() { [ "$1" != "$2" ] && [ "$(printf '%s\n%s\n' "$1" "$2" | sort -V | head -n 1)" = "$1" ]; }  # older <a> <b>: a is before b

# access <id> [new]: how to open the panel and connect. Secrets: only to a terminal, never into a log or a pipe
access() {
	if [ ! -t 1 ]; then
		say "Адрес панели, логин, пароль и ссылка здесь не показаны: вывод идёт не в терминал. Увидеть их: войдите на сервер и выполните"
		again install
		return
	fi
	ac_rb=$(engine readback "$1")
	rb() { plain "$(sed -n "s/^CSQTT_RB|$1|//p" <<<"$ac_rb" | head -n 1)"; }
	ac_web=$(rb web_port) ac_pass=$(rb web_pass) ac_secret=$(rb secret_path) ac_host=$(rb panel_host)
	[ -n "$ac_web" ] || { say "Данные сервера sqc-$1 не прочитались: $(rb error)"; return; }
	ac_secret=${ac_secret#/} ac_secret=${ac_secret%/}
	ac_quoted=${ac_pass//\\/\\\\}
	# the owner's link as the panel itself makes it: the last of its list. The password goes on curl's stdin, never in its arguments
	ac_link=$(printf 'url = "https://127.0.0.1:%s%s/api/links"\nheader = "Authorization: Bearer %s"\n' "$ac_web" "${ac_secret:+/$ac_secret}" "${ac_quoted//\"/\\\"}" |
		curl -sk --noproxy '*' -m 10 -K - 2>/dev/null | grep -o '"link":"[^"]*"' | tail -n 1 | cut -d'"' -f4)
	ac_user=$(rb web_user)
	say ""
	say "Сервер sqc-$1"
	# (the app can make a panel that opens on the server alone)
	ac_open=" и TCP $ac_web" ac_note=''
	[ "$(rb web_bind)" != 127.0.0.1 ] || { ac_open='' ac_host=127.0.0.1 ac_note=' (открывается только на самом сервере)'; }
	say "  Веб-панель:  https://${ac_host:-$(rb public_ip)}:$ac_web/${ac_secret:+$ac_secret/}$ac_note"
	say "  Логин:       ${ac_user:-admin}"
	say "  Пароль:      $ac_pass"
	[ -z "$ac_link" ] || say "  Ваша ссылка: $ac_link"
	say ""
	[ -n "$(rb cert_le)$(rb cert_from)" ] || say "Браузер предупредит о сертификате панели: это ожидаемо, продолжайте."
	say "В панели добавляйте участников: у каждого своя ссылка и QR-код."
	say "Если у хостера свой файрвол, откройте в нём UDP $(rb udp_port)$ac_open."
	[ "${2:-}" != new ] || say "«Защита от сканеров» включена: старые приложения не подключатся, пока в панели не выключить оба её переключателя."
}

# ── the commands ────────────────────────────────────────────────────────────────────────────────────────────────────
random() { head -c 8192 /dev/urandom | tr -dc "$2" | cut -c "1-$1"; }
private() { case $1 in 10.* | 192.168.* | 172.1[6-9].* | 172.2[0-9].* | 172.3[01].* | 100.6[4-9].* | 100.[7-9][0-9].* | 100.1[01][0-9].* | 100.12[0-7].*) return 0 ;; esac; return 1; }

# the plans, key by key as the app writes them (CreateRun, UpdateRun, Maintenance)
plan_create() {  # plan_create <id> <iface> <subnet> <udp> <web> <slot> <version> <core sha256> <address>
	cat <<EOF
action=create
id=$1
iface=$2
subnet=$3
udp=$4
web=$5
slot=$6
web_bind=
version=$7
core_sha=$8
public_ip=$9
panel_host=$9
web_user=admin
ports=$4 $5
EOF
}
plan_update() {  # plan_update <id> <version> <core sha256> <sha256 of the binary it runs> [docker]
	printf 'action=update\nid=%s\nversion=%s\ncore_sha=%s\n' "$1" "$2" "$3"
	plan_expect "$1" "$4" "${5:-systemd}"
	[ "${5:-}" != docker ] || plan_docker
}
plan_convert() {  # plan_convert <id> <what it runs in> <sha256 of the binary it runs>: to the other one
	printf 'action=convert\nid=%s\n' "$1"
	plan_expect "$1" "$3" "$2"
	if [ "$2" = docker ]; then echo mode=systemd; else plan_docker; fi
}
plan_expect() {
	[ "$3" = docker ] || echo "expect_unit=sanity-csqtt-$1.service"
	printf 'expect_bin=/opt/sanityprotocol/csqtt/%s/current/csqtt-server\nexpect_sha=%s\n' "$1" "$2"
}
plan_docker() { printf 'mode=docker\nrootfs_sha256=%s\nrootfs_url=%s\n' "$FS_SHA" "$BASE/csqtt-rootfs-$ARCH.tar.gz"; }
plan_remove() { printf 'action=remove\nid=%s\npurge=1\n' "$1"; }
plan_cert() { printf 'action=cert\nid=%s\ncert_from=%s\ncert_key=%s\npanel_host=%s\n' "$1" "$2" "$3" "$4"; }  # plan_cert <id> <chain> <key> <panel address>; no paths: stop

cmd_install() {
	in_move=$(ours | awk '$2 == "move" {print $1; exit}')
	[ -z "$in_move" ] || die "$(moving "$in_move")"
	in_cut=$(ours | awk '$2 == "cut" {print $1; exit}')
	[ -z "$in_cut" ] || die "Установка sqc-$in_cut прервалась. Удалите её: $(again uninstall)"
	in_have=$(ours | awk '$2 == "server" || $2 == "docker" {print $1}')
	if [ -n "$in_have" ]; then
		say "Сервер CSQTT здесь уже есть."
		for in_id in $in_have; do access "$in_id"; done
		[ $YES = 0 ] || return 0
		say ""
		yes_no "Поставить ещё один? [y/N]" n || return 0
	fi
	inspect
	stops '.*'
	in_bad=$(sed -n 's/^bad|//p' "$T/judged" | head -n 1)
	[ -z "$in_bad" ] || die "Порт $in_bad не подходит: занят или не из 1024–65535"
	in_addr=$ADDRESS
	[ -n "$in_addr" ] || in_addr=$(sed -n 's/^CSQTT_PRE|ipv4|.*|src=\([^|]*\).*/\1/p' "$T/report")
	# behind the hoster's NAT the box does not know its own address: asked where the server itself asks
	if [ -z "$ADDRESS" ] && { [ -z "$in_addr" ] || private "$in_addr"; }; then
		in_addr=$(curl -4 -fsS --connect-timeout 5 -m 10 https://api.ipify.org 2>/dev/null)
		[[ $in_addr =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "Внешний адрес сервера не определился. Укажите его: $(again 'install --address 203.0.113.5')"
	fi
	in_udp=$(judged udp) in_web=$(judged web)
	say ""
	say "Будет установлен сервер CSQTT $VERSION:"
	say "  адрес:       $in_addr"
	say "  подключения: UDP $in_udp"
	say "  веб-панель:  TCP $in_web"
	say "  сеть:        $(judged subnet), пересылка пакетов и сетевые буферы; порты откроются в файрволе сервера"
	in_others=$(foreign)
	[ -z "$in_others" ] || say "Останется без изменений:
$in_others"
	yes_no "Установить? [Y/n]" y || { say "Ничего не изменено"; return 0; }
	fetch_core
	until in_id=$(od -An -N3 -tx1 /dev/urandom | tr -d ' \n'); [ ! -e "$STATE/$in_id" ] && [ ! -e "$ROOT/$in_id" ]; do :; done
	plan_create "$in_id" "$(judged iface)" "$(judged subnet)" "$in_udp" "$in_web" "$(judged slot)" "$VERSION" "$CORE_SHA" "$in_addr" >"$T/up/plan"
	printf 'main_password=%s\nweb_pass=%s\nsecret_path=%s\n' "$(random 16 A-Za-z0-9)" "$(random 20 A-Za-z0-9)" "$(random 12 a-z0-9)" >"$T/up/secrets"
	run_plan
	run_ok || exit 1
	say "✓ Сервер установлен"
	access "$in_id" new
	say "Обновить или удалить его: та же команда с update или uninstall вместо install. Показать эти данные снова: install."
}

installed() { sha256sum "$ROOT/$1/current/csqtt-server" 2>/dev/null | cut -d' ' -f1; }
runs() {  # runs <id> <what>: it is up now
	if [ "$2" = docker ]; then [ "$(docker inspect -f '{{.State.Running}}' "sanity-csqtt-$1" 2>/dev/null)" = true ]
	else systemctl is-active --quiet "sanity-csqtt-$1.service"; fi
}

# one_port <id>: the other servers that start by themselves on this one's UDP or panel port, by name: ours, and one of the 2.5 app.
# Two that start take the port from each other, and which of them works is chosen in the app
one_port() {
	op_its=$(ports_of "$1" | sort)
	for op_d in "$STATE"/* csqtt csqtt25; do
		op_id=${op_d##*/}
		[ "$op_id" != "$1" ] && [ -n "$(comm -12 <(echo "$op_its") <(ports_of "$op_id" | sort))" ] && starts "$op_id" || continue
		case $op_id in csqtt*) echo "сервер $op_id" ;; *) echo "sqc-$op_id" ;; esac
	done | paste -sd, | sed 's/,/, /g'
}
docker_has() { systemctl is-active --quiet docker.service && docker inspect -f "$2" "$1" 2>/dev/null; }   # (asked while it runs: a question starts a stopped Docker)
ports_of() {  # ports_of <id, or csqtt, csqtt25>: "udp 46000" and "tcp 46002"
	case $1 in
	csqtt*)
		po_line=$(sed -n 's/^ExecStart=//p' "/etc/systemd/system/$1.service" 2>/dev/null | head -n 1)
		[ -n "$po_line" ] || po_line=$(docker_has "$1" '{{join .Args " "}}')
		[ -n "$po_line" ] || return 0
		# (one that names none runs on the app's own)
		if [ "$1" = csqtt ]; then po_udp=46000 po_web=46002; else po_udp=46100 po_web=46102; fi ;;
	*) po_line=$(cat "/etc/systemd/system/sanity-csqtt-$1.service" "$STATE/$1/docker" 2>/dev/null | sed -n 's/^ExecStart=//p' | head -n 1) po_udp='' po_web='' ;;
	esac
	awk -v udp="$po_udp" -v web="$po_web" '{for (i = 1; i < NF; i++) {if ($i == "--listen") {udp = $(i + 1); sub(/.*:/, "", udp)}; if ($i == "--web-port") web = $(i + 1)}}
		END {if (udp != "") print "udp " udp; if (web != "") print "tcp " web}' <<<"$po_line"
}
starts() {  # starts <id, or csqtt, csqtt25>: it runs, tries to, or will with the box (Docker starts one stopped by hand only under `always`)
	case $1 in csqtt*) st_name=$1 ;; *) st_name=sanity-csqtt-$1 ;; esac
	# (of the two a move that was cut off holds apart, one never starts: its marker says which)
	st_mark=$(cat "/etc/systemd/system/$st_name.service" "/etc/systemd/system/$st_name.service.d/sanity-move.conf" 2>/dev/null |
		sed -n 's|^ConditionPathExists=\(.*/moved\)$|\1|p' | head -n 1)
	case $st_mark in
	'') ;;
	!*) [ ! -e "${st_mark#!}" ] || return 1 ;;
	*) [ -e "$st_mark" ] || return 1 ;;
	esac
	case "$(systemctl is-enabled "$st_name.service" 2>/dev/null) $(systemctl is-active "$st_name.service" 2>/dev/null)" in
	"enabled "* | *" active" | *" activating") return 0 ;;
	esac
	case $(docker_has "$st_name" '{{.State.Status}} {{.HostConfig.RestartPolicy.Name}}') in running* | restarting* | *" always") return 0 ;; esac
	return 1
}

cmd_update() {
	up_list=$(ours)
	up_todo=''
	while read -r up_id up_what up_ver; do
		case $up_what in
		server | docker)
			up_port=$(one_port "$up_id")
			if [ -n "$up_port" ] && ! starts "$up_id"; then say "sqc-$up_id: выключен, на его порту работает другой сервер. Не обновляется"
			elif [ -n "$up_port" ]; then say "sqc-$up_id: на одном порту с ним $up_port, они мешают друг другу. Выберите в приложении, какой оставить, потом обновите"
			elif older "$VERSION" "$up_ver"; then say "sqc-$up_id: стоит более новая версия, $up_ver"
			elif [ "$up_ver" = "$VERSION" ] && runs "$up_id" "$up_what"; then say "sqc-$up_id: уже $VERSION"
			else say "sqc-$up_id: $up_ver → $VERSION"; up_todo="$up_todo $up_id"; fi ;;
		esac
	done <<<"$up_list"
	if ! grep -qE ' (server|docker) ' <<<"$up_list"; then nothing_here; exit 1; fi
	[ -n "$up_todo" ] || return 0
	yes_no "Обновить? Пользователи и настройки сохранятся, подключения прервутся на несколько секунд. [Y/n]" y || { say "Ничего не изменено"; return 0; }
	inspect
	stops 'DISK_LOW|RUNDIR_NOEXEC'
	fetch_core
	up_rc=0
	for up_id in $up_todo; do
		say "sqc-$up_id:"
		plan_update "$up_id" "$VERSION" "$CORE_SHA" "$(installed "$up_id")" "$(awk -v id="$up_id" '$1 == id && $2 == "docker" {print $2}' <<<"$up_list")" >"$T/up/plan"
		run_plan
		if run_ok; then say "✓ sqc-$up_id обновлён до $VERSION"; else
			up_rc=1
			[ "$CAUSE" != cancelled ] || break
		fi
	done
	return $up_rc
}

# docker_why (stdin: inspect.sh's report): why a server cannot run in Docker here (the app's DockerMode.refusal), or nothing
docker_why() {
	awk -F'|' '$1 == "CSQTT_PRE" && $2 == "docker" {for (i = 3; i <= NF; i++) {k = $i; sub(/=.*/, "", k); v[k] = substr($i, length(k) + 2)}}
		END {if (v["bin"] == "") print "не установлен"; else if (v["rootless"] == "1") print "работает без прав root (rootless), так нельзя"
			else if (v["flavour"] == "snap") print "установлен из snap, такой не подходит"; else if (v["flavour"] == "podman") print "заменён на Podman, он не подходит"}'
}

pick() {  # pick <servers, as ours() gives them> <question>: the one there is, or the one chosen: PICK_ID, PICK_WHAT, PICK_VER
	pi_n=$(grep -c . <<<"$1")
	REPLY=1
	if [ "$pi_n" -gt 1 ]; then
		[ $YES = 0 ] || die "Серверов несколько: запустите без -y и выберите"
		pi_i=0
		while read -r pi_id pi_what pi_ver; do
			pi_i=$((pi_i + 1))
			case $pi_what in docker) pi_ver="$pi_ver, в Docker" ;; kept) pi_ver="удалён раньше, остались его пользователи" ;; cut) pi_ver="незаконченная установка" ;; move) pi_ver="незаконченный перенос" ;; esac
			say "  $pi_i) sqc-$pi_id — $pi_ver"
		done <<<"$1"
		ask "$2 [1–$pi_n]" ''
	fi
	read -r PICK_ID PICK_WHAT PICK_VER <<<"$(awk -v n="$REPLY" 'NR == n' <<<"$1")"
	[ -n "$PICK_ID" ] || die "Нет такого номера. Ничего не изменено"
}

cmd_convert() {
	co_list=$(ours | grep -E ' (server|docker) ')
	[ -n "$co_list" ] || { nothing_here; exit 1; }
	pick "$co_list" "Какой перенести?"
	[ "$PICK_VER" = "$VERSION" ] || die "На sqc-$PICK_ID версия $PICK_VER, а переносится $VERSION. Сначала обновите его: $(again update)"
	co_port=$(one_port "$PICK_ID")
	[ -z "$co_port" ] || die "На одном порту с sqc-$PICK_ID ещё $co_port. Сначала выберите в приложении, какой оставить. Ничего не изменено"
	co_what="в Docker"
	[ "$PICK_WHAT" != docker ] || co_what="без Docker, как обычная служба"
	inspect
	stops 'DISK_LOW|RUNDIR_NOEXEC'
	if [ "$PICK_WHAT" = server ]; then
		co_why=$(docker_why <"$T/report")
		[ -z "$co_why" ] || die "Docker здесь $co_why. Ничего не изменено"
	fi
	arch
	if [ "$PICK_WHAT" = server ]; then
		if ! systemctl is-active --quiet docker.service; then say "Docker сейчас выключен: он будет запущен и станет включаться при загрузке VPS."
		elif ! systemctl is-enabled --quiet docker.service; then say "Docker станет включаться при загрузке VPS."; fi
	fi
	say "sqc-$PICK_ID будет работать $co_what. Пользователи, пароли, ссылки, адрес и порты останутся прежними."
	yes_no "Перенести? Подключения прервутся на несколько секунд и восстановятся сами. [Y/n]" y || { say "Ничего не изменено"; return 0; }
	plan_convert "$PICK_ID" "$PICK_WHAT" "$(installed "$PICK_ID")" >"$T/up/plan"
	run_plan
	run_ok || exit 1
	say "✓ sqc-$PICK_ID теперь работает $co_what"
}

# judged_cert <id> <chain> <key> <panel address>: what the server itself says of a pair: CE_WORD (good, refused, or nothing from a server too
# old to say), and after it CE_1, CE_2: the last day and the warning, or the field and the sentence
judged_cert() {
	IFS='|' read -r _ CE_WORD CE_1 CE_2 _ <<<"$("$ROOT/$1/current/csqtt-server" --check-cert "$2" "$3" "$4" 2>/dev/null | grep '^CSQTT_CERT|')"
	CE_2=$(plain "$CE_2")
}
cert_state() {  # cert_state <id>: one server's own certificate, for `cert` alone
	if [ ! -f "$STATE/$1/cert_from" ]; then say "sqc-$1: свои файлы не указаны"; return; fi
	{ read -r cs_cert; read -r cs_key; } <"$STATE/$1/cert_from"
	judged_cert "$1" "$STATE/$1/web_cert.pem" "$STATE/$1/web_key.pem" ''
	say "sqc-$1: свои файлы на сервере"
	say "  сертификат: $cs_cert"
	say "  ключ:       $cs_key"
	if [ "$CE_WORD" = good ]; then say "  действует до $CE_1"; else say "  $CE_2"; fi
	[ ! -s "$STATE/$1/cert_why" ] || say "  новый не принят: $(cat "$STATE/$1/cert_why")"
}

cmd_cert() {
	ce_list=$(ours | grep -E ' (server|docker) ')
	[ -n "$ce_list" ] || { nothing_here; exit 1; }
	if [ -z "$CERT$KEY$ADDRESS" ] && [ $OFF = 0 ]; then
		while read -r ce_id _; do cert_state "$ce_id"; done <<<"$ce_list"
		say "Указать файлы: $(again 'cert --cert /путь/fullchain.pem --key /путь/privkey.pem')"
		return 0
	fi
	pick "$ce_list" "Для какого сервера?"
	[ "$PICK_VER" = "$VERSION" ] || die "На sqc-$PICK_ID версия $PICK_VER, а нужна $VERSION. Сначала обновите его: $(again update)"
	if [ $OFF = 1 ]; then
		[ -z "$CERT$KEY$ADDRESS" ] || die "--off — без других параметров"
		[ -f "$STATE/$PICK_ID/cert_from" ] || { say "sqc-$PICK_ID: свои файлы и так не указаны"; return 0; }
		say "Панель sqc-$PICK_ID перестанет брать сертификат из ваших файлов и сделает свой: браузер предупредит при входе, а подписки попросят подтвердить сертификат."
		yes_no "Отключить свои файлы? [Y/n]" y || { say "Ничего не изменено"; return 0; }
		plan_cert "$PICK_ID" '' '' '' >"$T/up/plan"
		run_plan
		run_ok || exit 1
		say "✓ sqc-$PICK_ID: свои файлы больше не используются"
		return 0
	fi
	[ -n "$CERT" ] && [ -n "$KEY" ] || die "Нужны оба файла: --cert и --key"
	ce_rb=$(engine readback "$PICK_ID")
	ce_was=$(plain "$(sed -n 's/^CSQTT_RB|panel_host|//p' <<<"$ce_rb" | head -n 1)")
	! grep -q '^CSQTT_RB|web_bind|127\.0\.0\.1$' <<<"$ce_rb" || die "Панель sqc-$PICK_ID открывается только на самом сервере: сертификат ей не нужен"
	ce_host=${ADDRESS:-$ce_was}
	judged_cert "$PICK_ID" "$CERT" "$KEY" "$ce_host"
	case $CE_WORD in
	good) ;;
	refused)
		say "$CE_2. Ничего не изменено."
		ce_name=$(sed -n 's/^Сертификат выдан на \([A-Za-z0-9.-]*\).*/\1/p' <<<"$CE_2")
		[ "$CE_1" != host ] || [ -z "$ce_name" ] || say "Добавьте к команде: --address $ce_name"
		exit 1 ;;
	*) die "Сервер sqc-$PICK_ID не ответил на проверку. Ничего не изменено" ;;
	esac
	[ -z "$CE_2" ] || say "$CE_2."
	[ "$ce_host" = "$ce_was" ] || say "Панель будет открываться по $ce_host. Подписки со старым адресом перестанут обновляться, пока в них не нажать «Проверить сертификат», затем «Доверять новому». VPN у клиентов работает."
	yes_no "Поставить? [Y/n]" y || { say "Ничего не изменено"; return 0; }
	plan_cert "$PICK_ID" "$CERT" "$KEY" "$ce_host" >"$T/up/plan"
	run_plan
	CAUSE=${CAUSE#own certificate: }
	run_ok || exit 1
	say "✓ sqc-$PICK_ID: сертификат поставлен, действует до $CE_1. Продления панель подхватит сама."
}

cmd_uninstall() {
	un_list=$(ours)
	[ -n "$un_list" ] || { nothing_here; exit 1; }
	pick "$un_list" "Какой удалить?"
	un_id=$PICK_ID
	[ "$PICK_WHAT" != move ] || die "$(moving "$un_id")"
	# (run.sh refuses it too: said here before the question)
	[ ! -f "$STATE/$un_id/docker" ] || docker info >/dev/null 2>&1 || die "sqc-$un_id работает в Docker, а Docker не отвечает. Запустите его (systemctl start docker) и повторите. Ничего не изменено"
	say "Будет удалён sqc-$un_id: сервер, веб-панель, все пользователи, пароли и настройки. Вернуть их можно будет только из скачанной копии."
	# (no default: Enter alone is a no)
	[ $YES = 1 ] || { ask "Введите «удалить» (или yes):" ''; case $REPLY in удалить | yes) ;; *) die "Ничего не изменено" ;; esac; }
	plan_remove "$un_id" >"$T/up/plan"
	run_plan
	run_ok || exit 1
	say "✓ sqc-$un_id удалён"
	# the runs' logs go with the last server, under run.sh's own lock: a run the app has just started keeps its directory
	[ -e "$STATE" ] || { flock -n $LOCK rm -rf "$RUNS" && rmdir "${RUNS%/*}" 2>/dev/null; }
	return 0
}

nothing_here() {
	say "Серверов CSQTT, поставленных этой командой или приложением, здесь нет."
	nh_others=$(foreign)
	[ -z "$nh_others" ] || say "Есть другие:
$nh_others"
}

usage() {
	say "Сервер CSQTT $VERSION. Команды: install, update, convert, cert, uninstall"
	say "  convert         перенести сервер в Docker или обратно"
	say "  cert            свой сертификат для веб-панели: --cert файл --key файл, а без них — что стоит сейчас"
	say "  -y              без вопросов"
	say "  --port N        порт подключений, UDP (install)"
	say "  --web-port N    порт веб-панели, TCP (install)"
	say "  --address X     внешний адрес сервера или домен (install, cert)"
	say "  --cert, --key   полные пути к цепочке сертификатов и к ключу (cert)"
	say "  --off           больше не брать сертификат из своих файлов (cert)"
}

main() {
	# `bash -c "$(curl …)" install`, without the `--`: the word is the script's name then
	case $0 in install | update | convert | cert | uninstall) set -- "$0" "$@" ;; esac
	cmd=''
	while [ $# -gt 0 ]; do
		case $1 in
		install | update | convert | cert | uninstall) [ -z "$cmd" ] || die "Одна команда за раз"; cmd=$1 ;;
		-y | --yes) YES=1 ;;
		--off) OFF=1 ;;
		--port | --web-port | --address | --cert | --key)
			[ -n "${2:-}" ] || die "После $1 нужно значение"
			case $1 in --port) PORT=$2 ;; --web-port) WEB=$2 ;; --cert) CERT=$2 ;; --key) KEY=$2 ;; *) ADDRESS=$2 ;; esac
			shift ;;
		-h | --help) usage; return 0 ;;
		*) usage >&2; die "Неизвестно: $1" ;;
		esac
		shift
	done
	[ -n "$cmd" ] || { usage; return 1; }
	[[ $ADDRESS =~ ^([A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?)?$ ]] || die "--address: адрес IPv4 или домен, например vpn.example.net"
	case $CERT$KEY in *$'\n'*) die "В пути к файлу не может быть перевода строки" ;; esac
	[ "$cmd" = cert ] || [ -z "$CERT$KEY" ] && { [ "$cmd" = cert ] || [ $OFF = 0 ]; } || die "--cert, --key и --off — только для команды cert"
	case $VERSION in *@*) die "Это заготовка: готовый файл лежит в выпуске, $URL" ;; esac
	[ "$(id -u)" = 0 ] || die "Нужны права root: $(again "$cmd")"
	[ $YES = 1 ] || [ -t 0 ] || die "Нужен терминал. Запустите так: $(again "$cmd") — или добавьте -y, чтобы обойтись без вопросов"
	for tool in curl sha256sum awk systemctl flock od; do command -v $tool >/dev/null 2>&1 || die "На сервере нет $tool"; done
	# (an install on its way must not read as one cut off)
	[ ! -e $LOCK ] || flock -n $LOCK true || die "$BUSY"
	umask 077
	T=$(mktemp -d) || die "Нет места для временных файлов"
	trap 'rm -rf "$T"' EXIT
	mkdir "$T/up"
	fetch csqtt-run.sh "$SHA_RUN" "$T/up/run.sh"
	"cmd_$cmd"
}

main "$@"
