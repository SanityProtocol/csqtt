# shellcheck shell=dash
# SPDX-FileCopyrightText: 2026 SanityProtocol
# SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
#
# deploy v3's run on the VPS (CSQTT-APP-PLAN §6.3 "the run", §6.7; P2-PLAN §1.4; P2 B7a). The engine uploads lib/marker.sh and
# this file as one script into a private directory with the run's plan (key=value, no secret) and its secrets (0600), then:
#   sh run.sh start <run-id> <upload dir>   as root: one run per box (/run/sanity-csqtt-deploy.lock), its directory under
#                                           /var/lib/sanityprotocol/csqtt-deploy/<run-id>/, the last 5 kept, then detached
#                                           as the transient unit sanity-csqtt-deploy-<run-id>, whose life is the run's
#   sh <run dir>/run.sh tail <run-id> <offset>   as the login user, no sudo: CSQTT_TAIL|<active|ended>|<size>, then the
#                                           log's bytes from <offset>
#   sh <run dir>/run.sh cancel <run-id>     as root: the run stops at its next safe point (never inside the switch)
#   sh run.sh settle <run-id>               as root, by the guard: a convert that was cut off is finished or undone
#   sh run.sh status                        any user: one CSQTT_RUN line per run kept, which is how an interrupted run
#                                           (a log with no result and no live unit) is found
# The run (`exec`, in the unit) writes its log as marker lines: CSQTT_PHASE, CSQTT_PCT (never goes back), CSQTT_BEAT every
# 5 s while it waits (naming the wait), CSQTT_STEP, then CSQTT_RESULT|<kind>|<step>|<cause>|<next> and the end line.
# Results: ok, ok-unreachable-from-outside, failed-cleaned, failed-rolled-back, failed-not-rolled-back, and swg-install's
# installed-not-working (swgPanel is on the box and does not work yet). Secrets never reach the log: every line a command
# prints goes through run_redact, and the secrets file is deleted when the run ends. A copy a new server starts from comes sealed
# (`backup`), its one-time key in the secrets: what is left of an upload that was cut opens nothing.

PATH=/usr/sbin:/usr/bin:/sbin:/bin:$PATH
export LC_ALL=C
RUNS=/var/lib/sanityprotocol/csqtt-deploy
LOCK=/run/sanity-csqtt-deploy.lock
KEEP=5
# the guard of a convert under way (action_convert): there from its first change to its last
CV_GUARD=/etc/systemd/system/sanityprotocol-convert.service

run_dir() { echo "$RUNS/$1"; }
valid_id() { case $1 in '' | *[!a-z0-9-]*) return 1 ;; *) return 0 ;; esac; }

# An instance's id (P3 plan §0 item 26b, D1; the engine's InstanceId is the same rule, HandmadeTest feeds both): what follows
# sanity-csqtt- in its unit's or container's name, 1–11 of a-z 0-9 '-' starting with a letter or a digit (the server takes
# `--instance sqc-<id>` of up to 15), never ending in csqtt (its tag would hold a stock one, which the server refuses), never
# holding sqc- (inst_sweep takes every rule whose line CONTAINS SQC-<ID>_: removing ab would take the rules of sqc-ab), and
# none of the app's own names beside its instances (le, deploy-*). A create still makes 6 hex
inst_id_ok() {
	case $1 in '' | -* | *[!a-z0-9-]* | *csqtt | *sqc-* | le | deploy-*) return 1 ;; esac
	[ ${#1} -le 11 ]
}

cmd_start() {
	rs_id=$1 rs_up=$2
	# sudo passes the login's umask (027 on a hardened box) and a parent made under it would shut the login out of tail
	umask 022
	valid_id "$rs_id" || { csqtt_emit START refused "a run id is a-z, 0-9 and -"; csqtt_end; exit 2; }
	[ -f "$rs_up/plan" ] && [ -f "$rs_up/run.sh" ] || { csqtt_emit START refused "no plan in $rs_up"; csqtt_end; exit 2; }
	# a start that is refused leaves no copy beside its key (card p3-backup): the client uploads anew for the next one
	trap 'rm -f "$rs_up/secrets" "$rs_up/backup"' EXIT
	# one run per box: a held lock or a live run unit means another run (the app offers to watch it)
	rs_busy=''
	if [ -e $LOCK ] && ! flock -n $LOCK true 2>/dev/null; then rs_busy=lock; fi
	rs_live=$(systemctl list-units --no-legend --plain 'sanity-csqtt-deploy-*' 2>/dev/null | awk '$3 == "active" {print $1; exit}')
	if [ -n "$rs_busy" ] || [ -n "$rs_live" ]; then
		rs_live=${rs_live#sanity-csqtt-deploy-}
		csqtt_emit START busy "${rs_live%.service}"
		csqtt_end
		exit 3
	fi
	# no run lives: what a killed or rebooted run left of its secrets and raw output goes now (its own ExecStopPost covers a
	# stop; a power cut leaves them for this sweep)
	rm -f "$RUNS"/*/secrets "$RUNS"/*/out "$RUNS"/*/core "$RUNS"/*/rootfs "$RUNS"/*/backup 2>/dev/null
	mkdir -p "$RUNS" && chmod 755 "${RUNS%/*}" "$RUNS"
	rs_dir=$(run_dir "$rs_id")
	if [ -e "$rs_dir/log" ]; then csqtt_emit START refused "run $rs_id exists"; csqtt_end; exit 2; fi
	# the run dir lets others through to the files they may read (run.sh, plan), and lists nothing; the log is the login
	# user's own (P2-PLAN §1.2), whom sudo names, root when root signed in
	rs_uid=${SUDO_UID:-0}
	case $rs_uid in '' | *[!0-9]*) rs_uid=0 ;; esac
	mkdir -p "$rs_dir" && chmod 711 "$rs_dir"
	install -m 644 "$rs_up/run.sh" "$rs_dir/run.sh"
	install -m 644 "$rs_up/plan" "$rs_dir/plan"
	if [ -f "$rs_up/secrets" ]; then
		install -m 600 "$rs_up/secrets" "$rs_dir/secrets"
		# the upload's copy goes here, on the box: the engine's own removal needs a link that may be gone
		rm -f "$rs_up/secrets"
	fi
	# a release the run installs (create, update): root's only, its sha checked again before use
	[ ! -f "$rs_up/core" ] || install -m 700 "$rs_up/core" "$rs_dir/core"
	# Docker mode's root filesystem, when the client brought it (P2 B13a): its sha checked against the plan before use
	[ ! -f "$rs_up/rootfs" ] || install -m 600 "$rs_up/rootfs" "$rs_dir/rootfs"
	# the copy a new server starts from (card p3-backup)
	[ ! -f "$rs_up/backup" ] || { install -m 600 "$rs_up/backup" "$rs_dir/backup"; rm -f "$rs_up/backup"; }
	: >"$rs_dir/log" && chown "$rs_uid" "$rs_dir/log" && chmod 600 "$rs_dir/log"
	# the last KEEP runs are kept (the newest by name: run ids start with their UTC time)
	ls -1 "$RUNS" 2>/dev/null | sort | awk -v keep=$KEEP '{a[NR] = $0} END {for (i = 1; i <= NR - keep; i++) print a[i]}' |
		while IFS= read -r rs_old; do
			[ "$rs_old" = "$rs_id" ] || rm -rf "${RUNS:?}/$rs_old"
		done
	if ! systemd-run --unit "sanity-csqtt-deploy-$rs_id" --collect --quiet --property=KillMode=mixed \
		--property="ExecStopPost=/bin/rm -f $rs_dir/secrets $rs_dir/out $rs_dir/core $rs_dir/rootfs $rs_dir/backup" \
		--property="ExecStopPost=-/bin/sh -c '[ ! -f $CV_GUARD ] || systemctl start ${CV_GUARD##*/}'" \
		flock -n $LOCK /bin/sh "$rs_dir/run.sh" exec "$rs_id" >/dev/null 2>&1; then
		csqtt_emit START failed "systemd-run refused the run"
		csqtt_end
		exit 4
	fi
	csqtt_emit START started "$rs_id"
	csqtt_end
}

# run_live <run>: the run goes on; `deactivating` is a cut move being settled (ExecStopPost), whose result is still to come
run_live() {
	case $(systemctl is-active "sanity-csqtt-deploy-$1" 2>/dev/null) in active | deactivating) return 0 ;; esac
	return 1
}

cmd_tail() {
	rt_dir=$(run_dir "$1")
	[ -f "$rt_dir/log" ] || { printf 'CSQTT_TAIL|missing|0\n'; return 0; }
	# another login's run (its log is that login's own): said so, and the engine reads it through root
	[ -r "$rt_dir/log" ] || { printf 'CSQTT_TAIL|unreadable|0\n'; return 0; }
	rt_state=ended
	run_live "$1" && rt_state=active
	rt_size=$(wc -c <"$rt_dir/log" | tr -d ' ')
	printf 'CSQTT_TAIL|%s|%s\n' "$rt_state" "$rt_size"
	# a fixed size, read once: what the run writes meanwhile is the next tail's
	[ "$rt_size" -gt "$2" ] 2>/dev/null && tail -c +"$(($2 + 1))" "$rt_dir/log" | head -c "$((rt_size - $2))"
	return 0
}

cmd_cancel() {
	rc_dir=$(run_dir "$1")
	[ -d "$rc_dir" ] || { csqtt_emit CANCEL missing "$1"; csqtt_end; exit 2; }
	# a run that has ended has nothing to stop: say so, rather than leave a flag nobody reads (B7b review F3)
	if grep -q '^CSQTT_RESULT|' "$rc_dir/log" 2>/dev/null || [ "$(systemctl is-active "sanity-csqtt-deploy-$1" 2>/dev/null)" != active ]; then
		csqtt_emit CANCEL ended "$1"
		csqtt_end
		exit 0
	fi
	# (swgPanel's installer that has gone quiet may be stopped: swg_watch)
	if [ -e "$rc_dir/switching" ] && [ ! -e "$rc_dir/stoppable" ]; then
		csqtt_emit CANCEL refused "the switch has begun: the run finishes or undoes itself"
		csqtt_end
		exit 0
	fi
	: >"$rc_dir/cancel"
	csqtt_emit CANCEL requested "$1"
	csqtt_end
}

cmd_status() {
	for st_dir in "$RUNS"/*/; do
		[ -f "$st_dir/log" ] || continue
		st_id=$(basename "$st_dir")
		st_active=0
		run_live "$st_id" && st_active=1
		st_result=$(cat "$st_dir/result" 2>/dev/null)
		[ -n "$st_result" ] || st_result=$(grep '^CSQTT_RESULT|' "$st_dir/log" 2>/dev/null | tail -n 1 | cut -d'|' -f2)
		csqtt_emit RUN "id=$st_id" "active=$st_active" "result=$st_result" "action=$(sed -n 's/^action=//p' "$st_dir/plan" 2>/dev/null)"
	done
	csqtt_end
}

# ── the run itself (in its transient unit) ──────────────────────────────────────────────────────────────────────────
RUN_ID='' RUN_DIR='' RUN_LOG='' RUN_PCT=0 RUN_STEP=start RUN_BEAT=''

plan() { sed -n "s/^$1=//p" "$RUN_DIR/plan" | head -n 1; }

# every secret's value, replaced in whatever a command printed before it reaches the log
run_redact() {
	if [ -s "$RUN_DIR/secrets" ]; then
		awk 'NR == FNR {i = index($0, "="); if (i && length($0) > i) s[++n] = substr($0, i + 1); next}
			{for (k = 1; k <= n; k++) {while ((p = index($0, s[k])) > 0) $0 = substr($0, 1, p - 1) "***" substr($0, p + length(s[k]))}; print}' \
			"$RUN_DIR/secrets" -
	else
		cat
	fi
}

run_emit() { csqtt_emit "$@" >>"$RUN_LOG"; }

run_phase() {  # run_phase <name> <percent>
	RUN_STEP=$1
	run_emit PHASE "$1"
	[ "$2" -gt "$RUN_PCT" ] && RUN_PCT=$2 && run_emit PCT "$RUN_PCT"
	return 0
}

# A heartbeat while a step waits, naming what for (and, for the package lock, who holds it): written by its own process
# straight to the log, so the end line counts the log's marker lines rather than this shell's.
run_beat_start() {
	run_beat_stop
	(while :; do
		sleep 5
		rb_what=$1
		case $1 in
		*lock*) rb_who=$(apt_lock_holder); [ -z "$rb_who" ] || rb_what="$1: $rb_who" ;;
		# swgPanel's own programs (swg_stream): how long they have written nothing, and whether a stop would be taken now
		"the swgPanel "*)
			rb_q=$(swg_quiet)
			[ "$rb_q" -lt 300 ] || rb_what="$1: quiet $((rb_q / 60))"
			[ ! -e "$RUN_DIR/stoppable" ] || rb_what="$rb_what, stoppable" ;;
		esac
		csqtt_emit BEAT "$rb_what" >>"$RUN_LOG"
	done) &
	RUN_BEAT=$!
}

run_beat_stop() {
	[ -z "$RUN_BEAT" ] || { kill "$RUN_BEAT" 2>/dev/null; wait "$RUN_BEAT" 2>/dev/null; RUN_BEAT=''; }
	return 0
}

apt_lock_holder() {
	for al_f in /var/lib/dpkg/lock-frontend /var/lib/dpkg/lock; do
		[ -e "$al_f" ] || continue
		al_ino=$(stat -c %i "$al_f" 2>/dev/null) || continue
		al_pid=$(awk -v ino=":$al_ino" '$2 != "->" {n = length(ino); if (substr($6, length($6) - n + 1) == ino) {print $5; exit}}' /proc/locks)
		[ -n "$al_pid" ] && { echo "$(cat "/proc/$al_pid/comm" 2>/dev/null) ($al_pid)"; return 0; }
	done
}

# runs a step's command with its output in the log, redacted, and returns its status
run_cmd() {
	run_emit STEP "$RUN_STEP" "$(printf '%s\n' "$*" | run_redact)"
	rc_status=0
	# made 0600 first: the raw output may hold a secret until it is redacted (the command keeps its own umask)
	(umask 077 && : >"$RUN_DIR/out")
	"$@" >"$RUN_DIR/out" 2>&1 || rc_status=$?
	run_redact <"$RUN_DIR/out" | while IFS= read -r rc_line || [ -n "$rc_line" ]; do csqtt_emit OUT "$rc_line"; done >>"$RUN_LOG"
	rm -f "$RUN_DIR/out"
	return $rc_status
}

run_result() {  # run_result <kind> <cause> <next action>
	run_beat_stop
	case $1 in failed-cleaned | failed-rolled-back) aside_back ;; esac
	run_emit RESULT "$1" "$RUN_STEP" "$(printf '%s\n' "$2" | run_redact)" "$(printf '%s\n' "$3" | run_redact)"
	# the kind alone (no secret) where every login reads it: the log is its starting login's own (B7 verify N2)
	printf '%s\n' "$1" >"$RUN_DIR/result" && chmod 644 "$RUN_DIR/result"
	rm -f "$RUN_DIR/secrets" "$RUN_DIR/core" "$RUN_DIR/rootfs" "$RUN_DIR/backup"
	printf 'CSQTT_END|%s\n' "$(grep -c '^CSQTT_' "$RUN_LOG")" >>"$RUN_LOG"
	# the copy a server was made from (RUN_COPY: its state dir) goes once the good end is on the disk: a power cut in between
	# must find the one or the other (these two files alone: the client's next run comes at once, and a whole sync may be long)
	[ -z "${RUN_COPY:-}" ] || { sync "$RUN_DIR/result" "$RUN_LOG"; rm -f "$RUN_COPY/restore-in" "$RUN_COPY/restore-key"; }
	exit 0
}

# A safe point: a cancel asked for is honoured here, with what this run made so far undone by the action's own cleanup.
run_safe_point() {
	[ -e "$RUN_DIR/cancel" ] || return 0
	run_beat_stop
	command -v action_cleanup >/dev/null 2>&1 && action_cleanup
	run_result failed-cleaned "cancelled" "nothing to do: the box is as before this run"
}

# The plan's facts, checked against the box before anything is touched: something may have bound a port or taken the
# interface since the inspection. The plan's own instance counts as expected, so a re-run after an interruption goes on.
run_recheck() {
	run_phase recheck 2
	rr_own=$(plan iface)
	for rr_port in $(plan ports); do
		rr_line=$(ss -H -ltunp "( sport = :$rr_port )" 2>/dev/null | head -n 1)
		[ -n "$rr_line" ] || continue
		# a socket with no process is the kernel's (a WireGuard or AmneziaWG interface's port)
		rr_holder=$(printf '%s\n' "$rr_line" | sed -n 's/.*users:(("\([^"]*\)".*/\1/p')
		# a re-run after an interruption finds its own server on the port: ours, so it goes on
		[ "$(plan resume)" = 1 ] && [ "$rr_holder" = csqtt-server ] && continue
		# another server on the same port, caught between two of its restarts: this run sets it aside
		aside_holds "$rr_holder" && continue
		# a move takes over the stock install's ports: its stock server holds them until the switch (P2 B12)
		case ",$(plan own_ports)," in *",$rr_port,"*) [ "$rr_holder" = csqtt ] || [ "$rr_holder" = csqtt25 ] && continue ;; esac
		run_result failed-cleaned "port $rr_port is now held by ${rr_holder:-the kernel (a VPN interface)}" "check again: the app proposes another port"
	done
	rr_net=$(plan subnet)
	if [ -n "$rr_net" ] && [ "$(plan resume)" != 1 ]; then
		# every address and route on the box against the planned /24, read as inspect.sh reads them, which is all the planner
		# saw: a typed route (a swg-panel exit table's `prohibit 10.0.0.0/8`) bends only the traffic sent to its table (B7 verify N1).
		# A main-table route over a whole private range (10.0.0.0/8, 0.0.0.0/1…) is no conflict: our /24 inside it wins over it, and
		# the planner takes one there only where nothing else is free (Proposer.Taken.broad has the same rule: change both)
		rr_hit=$( { ip -4 -o addr show 2>/dev/null | awk '{print $4}'
			ip -4 route show table all 2>/dev/null | awk '$1 != "default" && $1 != "broadcast" && $1 != "local" && $1 ~ /^[0-9]/ {
				t = "main"; for (i = 2; i < NF; i++) if ($i == "table") t = $(i + 1); print $1, t}'; } |
			awk -v net="$rr_net" 'function n(a, p) {split(a, p, "."); return ((p[1] * 256 + p[2]) * 256 + p[3]) * 256 + p[4]}
				function same(a, b, l, i, d) {d = 1; for (i = l; i < 32; i++) d *= 2; return int(a / d) == int(b / d)}
				BEGIN {split(net, w, "/"); s = n(w[1])}
				{split($1, c, "/"); l = (c[2] == "") ? 32 : c[2] + 0; a = n(c[1])
				 if ($2 == "main" && (l <= 8 && same(a, n("10.0.0.0"), l) || l <= 12 && same(a, n("172.16.0.0"), l) || l <= 16 && same(a, n("192.168.0.0"), l))) next
				 if (same(s, a, (l < 24) ? l : 24)) {print $1; exit}}')
		[ -z "$rr_hit" ] || run_result failed-cleaned "$rr_net now overlaps $rr_hit" "check again: the app proposes another subnet"
	fi
	if [ -n "$rr_own" ] && ip link show "$rr_own" >/dev/null 2>&1 && [ "$(plan resume)" != 1 ]; then
		run_result failed-cleaned "interface $rr_own appeared" "check again"
	fi
	rr_unit=$(plan expect_unit) rr_sha=$(plan expect_sha) rr_bin=$(plan expect_bin)
	# a move cut off after its switch holds the box through its marker, and its finish may have taken the stock unit and binary
	# already: the run settles it (mv_settle) before anything of the stock install counts (B12 review F2)
	if [ -n "$(plan move_role)" ] && [ "$(plan resume)" = 1 ] && [ -f "/var/lib/sanityprotocol/csqtt/$(plan id)/moved" ]; then
		rr_unit='' rr_sha=''
	fi
	if [ -n "$rr_unit" ] && ! systemctl cat "$rr_unit" >/dev/null 2>&1; then
		run_result failed-cleaned "$rr_unit is gone" "check again"
	fi
	# an update cut off before holds the binary until this run resolves it (action_update's up_recover, B10 review F2)
	[ "$(plan action)" != update ] || [ ! -f "/var/lib/sanityprotocol/csqtt/$(plan id)/update.pending" ] || rr_sha=''
	if [ -n "$rr_sha" ]; then
		rr_now=$(sha256sum "$rr_bin" 2>/dev/null | cut -d' ' -f1)
		# an update that landed before a cut (a boot cleared its record) finds its own target there: «Продолжить» goes on, as the
		# same build again (B10 verify of round 2, L1)
		[ "$rr_now" = "$rr_sha" ] || { [ "$(plan action)" = update ] && [ "$rr_now" = "$(plan core_sha)" ]; } ||
			run_result failed-cleaned "$rr_bin changed since the check" "check again"
	fi
}

# selftest: the skeleton's own action (the zoo's cells for B7a): the re-check, a marker it creates and its cleanup removes,
# then `steps` safe points of `step_seconds` each, waiting with a heartbeat. The real actions are B8's onward.
action_selftest() {
	run_phase stage 10
	mkdir -p "$RUN_DIR/selftest" && : >"$RUN_DIR/selftest/made"
	action_cleanup() { rm -rf "$RUN_DIR/selftest"; }
	st_n=$(plan steps) st_s=$(plan step_seconds)
	st_i=1
	while [ "$st_i" -le "${st_n:-3}" ]; do
		run_safe_point
		run_phase "step $st_i" $((10 + st_i * 80 / ${st_n:-3}))
		run_beat_start "step $st_i of ${st_n:-3}"
		sleep "${st_s:-2}"
		run_beat_stop
		st_i=$((st_i + 1))
	done
	run_safe_point
	run_cmd sh -c 'echo "selftest done; a secret, if any, is $(cat '"$RUN_DIR"'/secrets 2>/dev/null | head -n 1 | cut -d= -f2)"'
	run_phase "done" 100
	run_result ok "" ""
}

# ── servers set aside (card p3-move-twice): two that start on one port take it from each other, so a move, a restart and a
# restore name the others in the plan (`aside`: ids of ours; `aside_units`, `aside_containers`: a stock install's). Each is
# switched off and stopped, nothing of it deleted: it comes back by the same choice made the other way. How each was is kept in
# the run's directory, and a run that fails puts it back ──────────────────────────────────────────────────────────────────
aside_check() {  # before anything changes
	for as_v in $(plan aside | tr , ' '); do
		inst_id_ok "$as_v" && [ "$as_v" != "$(plan id)" ] || run_result failed-cleaned "bad instance id $as_v" "update the app"
		[ ! -f "/var/lib/sanityprotocol/csqtt/$as_v/docker" ] || dk_answers || run_result failed-cleaned "Docker does not answer" "start Docker, then try again"
	done
	for as_v in $(plan aside_units | tr , ' '); do
		fr_ok main unit "$as_v" || fr_ok side unit "$as_v" || run_result failed-cleaned "$as_v is not a stock unit" "update the app"
	done
	for as_v in $(plan aside_containers | tr , ' '); do
		fr_ok main container "$as_v" || fr_ok side container "$as_v" || run_result failed-cleaned "$as_v is not a stock container" "update the app"
		dk_answers || run_result failed-cleaned "Docker does not answer" "start Docker, then try again"
	done
}
# aside_holds <process>: a port it has is one this run frees by setting its server aside
aside_holds() {
	case $1 in
	csqtt-server) [ -n "$(plan aside)" ] ;;
	csqtt | csqtt25) [ -n "$(plan aside_units)$(plan aside_containers)" ] ;;
	*) return 1 ;;
	esac
}
aside_any() { [ -n "$(plan aside)$(plan aside_units)$(plan aside_containers)" ]; }
# aside_keep unit|container <name>: the one that stays starts with the box from here on, before the others no longer do: a power
# cut in between leaves one that serves (`always`: Docker starts such a container with the box even after a stop by hand). How it
# was is kept too: a run that fails leaves it as it found it
aside_keep() {
	aside_any || return 0
	aside_note "$1" "$2" || return 1
	if [ "$1" = unit ]; then run_cmd systemctl enable "$2"; else run_cmd docker update --restart=always "$2"; fi
	return 0
}
# aside_serves unit|container <name>: it has its panel's port, which one of two on a port gets; the other is between two restarts
aside_serves() {
	if [ "$1" = unit ]; then an_pid=$(systemctl show -p MainPID "$2" 2>/dev/null | sed 's/^MainPID=//')
	else an_pid=$(docker inspect -f '{{.State.Pid}}' "$2" 2>/dev/null); fi
	[ "${an_pid:-0}" != 0 ] && ss -H -ltnp 2>/dev/null | grep -q "pid=$an_pid,"
}
# aside_note unit|container <name>: how it is now, kept: whether it starts by itself, and 0 off, 1 on, 2 serving. 1: it is not here,
# 2: it cannot be kept. What the run this one continues kept of it stands
aside_note() {
	if [ "$1" = unit ]; then
		systemctl cat "$2" >/dev/null 2>&1 || return 1
		an_on=$(systemctl is-enabled "$2" 2>/dev/null)
		case $(systemctl is-active "$2" 2>/dev/null) in active | activating | reloading) an_ran=1 ;; *) an_ran=0 ;; esac
	else
		an_on=$(docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' "$2" 2>/dev/null) || return 1
		case $(docker inspect -f '{{.State.Status}}' "$2" 2>/dev/null) in running | restarting) an_ran=1 ;; *) an_ran=0 ;; esac
	fi
	! grep -q "^$1 $2 " "$RUN_DIR/aside" 2>/dev/null || return 0
	[ $an_ran = 0 ] || ! aside_serves "$1" "$2" || an_ran=2
	printf '%s %s %s %s\n' "$1" "$2" "${an_on:-no}" "$an_ran" >>"$RUN_DIR/aside" && sync "$RUN_DIR/aside" || return 2
}
# aside_from <run>: what a move that was cut off had set aside is this run's to put back, should it fail too
aside_from() {
	[ -z "$1" ] || [ ! -s "$RUNS/$1/aside" ] || mv -f "$RUNS/$1/aside" "$RUN_DIR/aside"
}
aside_one() {  # aside_one unit|container <name>; 1: it runs on
	aside_note "$1" "$2" || { [ $? = 1 ]; return; }
	if [ "$1" = unit ]; then
		run_cmd systemctl disable --now "$2"
		case $(systemctl is-active "$2" 2>/dev/null) in active | activating | reloading | deactivating) return 1 ;; esac
	else
		run_cmd docker update --restart=no "$2" && run_cmd docker stop -t 15 "$2"
	fi
}
aside_take() {
	for as_v in $(plan aside | tr , ' '); do
		if [ -f "/var/lib/sanityprotocol/csqtt/$as_v/docker" ]; then aside_one container "sanity-csqtt-$as_v"
		else aside_one unit "sanity-csqtt-$as_v.service"; fi || return 1
	done
	for as_v in $(plan aside_units | tr , ' '); do aside_one unit "$as_v" || return 1; done
	for as_v in $(plan aside_containers | tr , ' '); do aside_one container "$as_v" || return 1; done
}
aside_on() { if [ "$1" = unit ]; then run_cmd systemctl start --no-block "$2"; else run_cmd docker start "$2"; fi; }
aside_off() { if [ "$1" = unit ]; then run_cmd systemctl stop "$2"; else run_cmd docker stop -t 15 "$2"; fi; }
# the one that served gets the port first, with every other one stopped (the one chosen included): two that start together leave
# it to chance whose clients have a VPN
aside_back() {
	[ -s "${RUN_DIR:-/nowhere}/aside" ] || return 0
	# (the record goes first: a result of this run is said once)
	mv -f "$RUN_DIR/aside" "$RUN_DIR/aside.was"
	ab_first=$(awk '$4 == 2 {print $1, $2; exit}' "$RUN_DIR/aside.was")
	if [ -n "$ab_first" ]; then
		while read -r ab_kind ab_name ab_on ab_ran; do
			[ "$ab_kind $ab_name" = "$ab_first" ] || aside_off "$ab_kind" "$ab_name"
		done <"$RUN_DIR/aside.was"
		aside_on "${ab_first% *}" "${ab_first#* }"
		ab_try=0
		until aside_serves "${ab_first% *}" "${ab_first#* }" || [ $ab_try -ge 15 ]; do sleep 1; ab_try=$((ab_try + 1)); done
	fi
	while read -r ab_kind ab_name ab_on ab_ran; do
		if [ "$ab_kind" = unit ]; then
			if [ "$ab_on" = enabled ]; then run_cmd systemctl enable "$ab_name"; else run_cmd systemctl disable "$ab_name"; fi
		# (a move's own stock container has its restart policy back from MV_STOCK)
		elif [ "$ab_name" != "${cr_mv_ctr:-}" ]; then run_cmd docker update --restart="$ab_on" "$ab_name"; fi
		if [ "$ab_ran" = 0 ]; then aside_off "$ab_kind" "$ab_name"; else aside_on "$ab_kind" "$ab_name"; fi
	done <"$RUN_DIR/aside.was"
	return 0
}
# the others stay aside from here on: the one that took their place serves
aside_done() { rm -f "$RUN_DIR/aside"; }

# ── create: a new instance of ours (P2-PLAN §1.5; P2 B8) ─────────────────────────────────────────────────────────────
# manifest.json is written first and names each object as it is made, so a failure or a cancel removes exactly those. Its
# four fields: schema, the instance id, the objects (kind and path, in the order made), the host changes (B9's).
mf_write() {
	{
		# run: the run that made the instance; a continuation may undo only what that run, cut off, left (B8 verify F8)
		printf '{"schema":1,"id":"%s","run":"%s","objects":[' "$MF_ID" "$RUN_ID"
		mf_sep=
		while read -r mf_kind mf_path; do
			[ -n "$mf_kind" ] || continue
			printf '%s{"kind":"%s","path":"%s"}' "$mf_sep" "$mf_kind" "$mf_path"
			mf_sep=,
		done <<EOF
$MF_OBJECTS
EOF
		printf '],"host":['
		mf_sep=
		while read -r mf_kind mf_rest; do
			[ -n "$mf_kind" ] || continue
			printf '%s{"kind":"%s"' "$mf_sep" "$mf_kind"
			for mf_kv in $mf_rest; do printf ',"%s":"%s"' "${mf_kv%%=*}" "${mf_kv#*=}"; done
			printf '}'
			mf_sep=,
		done <<EOF
$MF_HOST
EOF
		printf ']}\n'
	} >"$MF.new" && chmod 600 "$MF.new" && mv -f "$MF.new" "$MF"
}

mf_add() {  # mf_add <kind> <path>: named before it is made
	MF_OBJECTS="$MF_OBJECTS
$1 $2"
	[ ! -d "${MF%/*}" ] || mf_write
}

# ── host changes (APP-PLAN §6.9, P2-PLAN §1.6; P2 B9): each check-then-apply, named in the manifest's host list as made
# (kind key=value…, values without spaces), and undone, newest first, by a run that fails: only what this run added ─────
HOST_DROPIN=/etc/sysctl.d/99-sanity-csqtt.conf
# the floors 2.5.3's deploy set, raise-only (D8; for tcp_rmem/tcp_wmem the maximum), and forwarding, which the server also
# re-asserts at every start
HOST_FLOORS='net.ipv4.ip_forward 1
net.core.rmem_max 67108864
net.core.wmem_max 67108864
net.ipv4.tcp_rmem 67108864
net.ipv4.tcp_wmem 67108864
net.core.netdev_max_backlog 10000
net.core.somaxconn 65535
net.ipv4.tcp_mtu_probing 1'
# the server's own tuning (rust-server/tokio_io.rs KERNEL_PARAMETERS, --host-tuning auto), set by the run for an instance in
# Docker, whose server cannot write /proc/sys there: rp_filter loose (its TPROXY path needs it), fq and BBR, the TCP knobs
# (P2 B13a review F5)
HOST_TUNING='net.ipv4.conf.all.rp_filter 2
net.ipv4.conf.default.rp_filter 2
net.core.default_qdisc fq
net.ipv4.tcp_congestion_control bbr
net.ipv4.tcp_sack 1
net.ipv4.tcp_dsack 1
net.ipv4.tcp_reordering 15
net.ipv4.tcp_window_scaling 1
net.ipv4.tcp_fastopen 3
net.ipv4.tcp_slow_start_after_idle 0'

host_add() {  # host_add <kind> [key=value…]
	MF_HOST="$MF_HOST
$*"
	[ ! -d "${MF%/*}" ] || mf_write
}

# the firewall the openings go through: ufw or firewalld when active, else iptables when INPUT drops (its policy, or a
# last rule that drops everything), else none. A native nft table that drops input is not edited: the outside check names it
host_fw_mode() {
	if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | head -n 1 | grep -q 'Status: active'; then
		echo ufw
	elif [ "$(systemctl is-active firewalld 2>/dev/null)" = active ]; then
		echo firewalld
	elif iptables -w 5 -S INPUT 2>/dev/null | awk '$1 == "-P" && ($3 == "DROP" || $3 == "REJECT") {d = 1}
		$1 == "-A" && $3 == "-j" && ($4 == "DROP" || $4 == "REJECT") {d = 1} END {exit !d}'; then
		echo iptables
	else
		echo none
	fi
}

# host_ufw_open <port/proto>: ufw lets everybody in there already; a rule for one address opens nothing to the others (item 45)
host_ufw_open() { ufw status 2>/dev/null | grep -qE "^$1[[:space:]]+ALLOW[[:space:]]+Anywhere([[:space:]]|\$)"; }

# waits for the package lock up to 20 minutes, the heartbeat naming its holder; false when it is still held
host_lock_wait() {
	[ -n "$(apt_lock_holder)" ] || return 0
	run_beat_start "the package lock"
	hl_i=0
	while [ -n "$(apt_lock_holder)" ]; do
		hl_i=$((hl_i + 1))
		[ $hl_i -le 240 ] || { run_beat_stop; return 1; }
		# a cancel is honoured while waiting: nothing is made yet (B9 review F2)
		run_safe_point
		sleep 5
	done
	run_beat_stop
}

# iptables, which the server's NAT needs (Alma ships without it): installed, never removed by an undo
host_iptables() {
	command -v iptables >/dev/null 2>&1 && return 0
	run_safe_point
	hi_step=$RUN_STEP
	run_phase packages 12
	if command -v apt-get >/dev/null 2>&1; then
		host_lock_wait || cr_fail "the package lock is held by $(apt_lock_holder)" "wait for it to finish, then try again"
		# a dpkg run cut off before leaves packages half-configured, and apt refuses until they are: once (DE-O4)
		[ -z "$(dpkg --audit 2>/dev/null)" ] || run_cmd env DEBIAN_FRONTEND=noninteractive dpkg --configure -a --force-confold </dev/null
		hi_apt="env DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends -o Dpkg::Options::=--force-confold iptables"
		run_beat_start "the package manager"
		# shellcheck disable=SC2086 # the words of ours
		run_cmd $hi_apt </dev/null || { run_cmd env DEBIAN_FRONTEND=noninteractive apt-get update -q </dev/null && run_cmd $hi_apt </dev/null; } ||
			{ run_beat_stop; cr_fail "iptables could not be installed" "check the box's package sources, then try again"; }
		run_beat_stop
	elif command -v dnf >/dev/null 2>&1; then
		# EL 9 and Fedora name it iptables-nft, EL 8 iptables (B9 review F3; 2.5.3's deploy tried both)
		run_beat_start "the package manager"
		run_cmd dnf install -y -q iptables-nft </dev/null || run_cmd dnf install -y -q iptables </dev/null ||
			{ run_beat_stop; cr_fail "iptables could not be installed" "check the box's package sources, then try again"; }
		run_beat_stop
	else
		cr_fail "iptables is not installed (the server's NAT needs it)" "install iptables and try again"
	fi
	host_add package name=iptables
	RUN_STEP=$hi_step
}

# the floors, each raised only when lower and not in our drop-in already (another instance of ours set it), with what it
# was kept beside it; sysctl.d takes no comment after a value, so each comment has a line of its own
host_sysctl() {  # host_sysctl [tuning]: the floors; with `tuning`, the server's own values too (an instance in Docker)
	hs_list=$HOST_FLOORS
	[ "${1:-}" != tuning ] || hs_list="$HOST_FLOORS
$HOST_TUNING"
	while read -r hs_key hs_floor; do
		[ -n "$hs_key" ] || continue
		grep -q "^$hs_key = " "$HOST_DROPIN" 2>/dev/null && continue
		hs_now=$(sysctl -n "$hs_key" 2>/dev/null | tr -s '\t ' '  ')
		[ -n "$hs_now" ] || continue
		case $hs_key in
		*.tcp_rmem | *.tcp_wmem)
			# shellcheck disable=SC2086 # three numbers
			set -- $hs_now
			[ $# = 3 ] && [ "$3" -lt "$hs_floor" ] 2>/dev/null || continue
			hs_set="$1 $2 $hs_floor"
			;;
		net.ipv4.ip_forward) hs_set=1 ;;
		# the server's own tuning (in Docker its container cannot write /proc/sys): set as the server would, not raised
		*.rp_filter | *.default_qdisc | *.tcp_congestion_control | *.tcp_sack | *.tcp_dsack | *.tcp_reordering | \
			*.tcp_window_scaling | *.tcp_fastopen | *.tcp_slow_start_after_idle)
			# (kept even where the box has it already: a running systemd instance's server may have set it, and may go before
			# a reboot: P2 B13a verify)
			hs_set=$hs_floor
			;;
		*)
			[ "$hs_now" -lt "$hs_floor" ] 2>/dev/null || continue
			hs_set=$hs_floor
			;;
		esac
		# writing ip_forward resets accept_redirects to !forwarding (the kernel's devinet): kept to put back beside it
		hs_redir=''
		[ "$hs_key" != net.ipv4.ip_forward ] || hs_redir="redirects=$(sysctl -n net.ipv4.conf.all.accept_redirects 2>/dev/null)"
		if [ "$hs_now" != "$hs_set" ]; then
			run_cmd sysctl -w "$hs_key=$hs_set"
			# procps answers 0 for a write the kernel refused (a container's read-only /proc/sys): read back (B9 review F6)
			if [ "$(sysctl -n "$hs_key" 2>/dev/null | tr -s '\t ' '  ')" != "$hs_set" ]; then
				[ "$hs_key" != net.ipv4.ip_forward ] || cr_fail "this box refuses forwarding (net.ipv4.ip_forward)" "ask the hoster to allow it"
				run_emit OUT "$hs_key stays $hs_now: the box refuses it; the server works with what it has"
				continue
			fi
		fi
		host_add sysctl "key=$hs_key" "was=$(printf '%s' "$hs_now" | tr ' ' ,)" "set=$(printf '%s' "$hs_set" | tr ' ' ,)" $hs_redir
		[ -f "$HOST_DROPIN" ] || printf '# SanityProtocol csqtt (APP-PLAN §6.9): forwarding and raise-only floors (and, for an instance in Docker, the server'"'"'s own tuning); each set from the value above it\n' >"$HOST_DROPIN"
		printf '# %s was %s\n%s = %s\n' "$hs_key" "$hs_now" "$hs_key" "$hs_set" >>"$HOST_DROPIN"
	done <<EOF
$hs_list
EOF
}

# the openings: UDP always, the panel's TCP unless it is local only; firewalld's interface in a zone of our own whose target
# stays default (no host port opens to VPN clients) with a forwarding policy out of it (§1.6). iptables' are the unit's own
host_firewall() {
	case $cr_fw in
	ufw)
		for hf_r in $cr_open; do
			host_ufw_open "$hf_r" && continue
			host_add ufw "rule=$hf_r"
			run_cmd ufw allow "$hf_r" comment "sqc-$cr_id" || cr_fail "ufw would not open $hf_r"
		done
		;;
	firewalld)
		hf_zone=$(firewall-cmd --get-default-zone 2>/dev/null)
		for hf_r in $cr_open; do
			firewall-cmd -q --permanent --zone="$hf_zone" --query-port="$hf_r" 2>/dev/null && continue
			host_add firewalld-port "zone=$hf_zone" "port=$hf_r"
			run_cmd firewall-cmd -q --permanent --zone="$hf_zone" --add-port="$hf_r" || cr_fail "firewalld would not open $hf_r"
		done
		host_add firewalld-zone "zone=sqc$cr_id"
		run_cmd firewall-cmd -q --permanent --new-zone="sqc$cr_id" &&
			run_cmd firewall-cmd -q --permanent --zone="sqc$cr_id" --add-interface="$cr_iface" ||
			cr_fail "firewalld would not take $cr_iface into a zone of its own"
		# its clients reach the instance's own ports through the tunnel too (its panel); every other host port stays closed
		# to them (M-122), which also closes the panel's «Локальный прокси» route on this box: named in the plan (B9 review F1)
		for hf_r in $cr_open; do
			run_cmd firewall-cmd -q --permanent --zone="sqc$cr_id" --add-port="$hf_r" || cr_fail "firewalld would not open $hf_r to $cr_iface"
		done
		host_add firewalld-policy "policy=sqc$cr_id-fwd"
		run_cmd firewall-cmd -q --permanent --new-policy="sqc$cr_id-fwd" ||
			cr_fail "this firewalld has no policies (0.9 or newer is needed)" "update firewalld, then try again"
		run_cmd firewall-cmd -q --permanent --policy="sqc$cr_id-fwd" --add-ingress-zone="sqc$cr_id" &&
			run_cmd firewall-cmd -q --permanent --policy="sqc$cr_id-fwd" --add-egress-zone=ANY &&
			run_cmd firewall-cmd -q --permanent --policy="sqc$cr_id-fwd" --set-target=ACCEPT ||
			cr_fail "firewalld would not let $cr_iface forward"
		# the reload drops firewalld's runtime-only rules (fail2ban's bans): named in the plan; an undo reloads only after it
		host_add firewalld-reload
		run_cmd firewall-cmd -q --reload || cr_fail "firewalld would not reload"
		;;
	esac
}

# this run's host changes undone, newest first; a package installed stays
host_undo() {
	hu_list=$(printf '%s\n' "$MF_HOST" | awk 'NF {l[++n] = $0} END {for (i = n; i > 0; i--) print l[i]}')
	hu_reload=0
	# Docker started or enabled by this run stays so while another instance of ours relies on it (this run's own container is
	# gone by now): decided once, before anything is stopped, by our containers alone (old ones of others' revived by our start
	# do not count; a docker call after the stop would start it again through its socket: P2 B13a verify N1)
	hu_docker_kept=0
	if printf '%s\n' "$hu_list" | grep -q '^service-'; then
		[ -z "$(docker ps -aq --filter name=^sanity-csqtt- 2>/dev/null)" ] || hu_docker_kept=1
	fi
	while read -r hu_kind hu_rest; do
		hu_key='' hu_was='' hu_rule='' hu_zone='' hu_port='' hu_policy='' hu_redir='' hu_unit=''
		for hu_kv in $hu_rest; do
			case $hu_kv in
			key=*) hu_key=${hu_kv#key=} ;; was=*) hu_was=${hu_kv#was=} ;; rule=*) hu_rule=${hu_kv#rule=} ;; redirects=*) hu_redir=${hu_kv#redirects=} ;;
			unit=*) hu_unit=${hu_kv#unit=} ;;
			zone=*) hu_zone=${hu_kv#zone=} ;; port=*) hu_port=${hu_kv#port=} ;; policy=*) hu_policy=${hu_kv#policy=} ;;
			esac
		done
		case $hu_kind in
		sysctl)
			sysctl -q -w "$hu_key=$(printf '%s' "$hu_was" | tr , ' ')" 2>/dev/null
			[ -z "$hu_redir" ] || sysctl -q -w "net.ipv4.conf.all.accept_redirects=$hu_redir" 2>/dev/null
			[ ! -f "$HOST_DROPIN" ] || sed -i "/^# $hu_key was /d; /^$hu_key = /d" "$HOST_DROPIN"
			grep -q '^[a-z]' "$HOST_DROPIN" 2>/dev/null || rm -f "$HOST_DROPIN"
			;;
		ufw) ufw delete allow "$hu_rule" >/dev/null 2>&1 ;;
		firewalld-port) firewall-cmd -q --permanent --zone="$hu_zone" --remove-port="$hu_port" 2>/dev/null ;;
		firewalld-zone) firewall-cmd -q --permanent --delete-zone="$hu_zone" 2>/dev/null ;;
		firewalld-policy) firewall-cmd -q --permanent --delete-policy="$hu_policy" 2>/dev/null ;;
		# this run reloaded: its permanent changes went live, so taking them back needs a reload too (B9 review F5)
		firewalld-reload) hu_reload=1 ;;
		# Docker enabled at boot or started by this run (P2 B13a): back as it was, unless another instance of ours made since
		# relies on it (review F3, verify N1)
		service-enabled) [ $hu_docker_kept = 1 ] || systemctl disable "$hu_unit" >/dev/null 2>&1 ;;
		service-started) [ $hu_docker_kept = 1 ] || systemctl stop "$hu_unit" >/dev/null 2>&1 ;;
		esac
	done <<EOF
$hu_list
EOF
	[ $hu_reload = 0 ] || firewall-cmd -q --reload 2>/dev/null
	return 0
}

# mf_objects_ours <id> (stdin: a manifest's objects, `kind path` lines): those that are the instance's own by their names: its two
# directories, its unit, its docker file, a move's drop-in on the stock unit, its container, our images. A cut-off run's undo
# («Продолжить», a move's settle) removes what the manifest it reads from the box names: a corrupt one must not reach a path
# outside our roots (P2-PLAN §2.4 «a corrupt manifest»; the operator's word of 2026-11-24, the guard)
mf_objects_ours() {
	while read -r mo_kind mo_path; do
		[ -n "$mo_kind" ] || continue
		case $mo_path in *..*) continue ;; esac
		case "$mo_kind $mo_path" in
		"dir /opt/sanityprotocol/csqtt/$1" | "dir /var/lib/sanityprotocol/csqtt/$1" | "unit /etc/systemd/system/sanity-csqtt-$1.service" | \
			"file /var/lib/sanityprotocol/csqtt/$1/docker" | "container sanity-csqtt-$1") ;;
		"file /etc/systemd/system/"*".service.d/sanity-move.conf" | "image sanity-csqtt:"* | "image sanity-csqtt-rootfs:"*) ;;
		*) continue ;;
		esac
		printf '%s %s\n' "$mo_kind" "$mo_path"
	done
	return 0
}

# removes what this run made, newest first: the unit before the files it runs, then any parent left empty
mf_undo() {
	mu_list=$(printf '%s\n' "$MF_OBJECTS" | awk 'NF {l[++n] = $0} END {for (i = n; i > 0; i--) print l[i]}')
	while read -r mu_kind mu_path; do
		case $mu_kind in
		unit)
			systemctl disable --now "${mu_path##*/}" >/dev/null 2>&1
			rm -f "$mu_path"
			systemctl daemon-reload
			systemctl reset-failed "${mu_path##*/}" >/dev/null 2>&1
			;;
		dir) rm -rf "$mu_path" ;;
		# Docker mode's (P2 B13a): the container, and an image Docker removes only while no container of anyone's uses it
		container) docker rm -f "$mu_path" >/dev/null 2>&1 ;;
		image) dk_image_rm "$mu_path" ;;
		# a single file this run wrote (the move's drop-in on the stock unit)
		file)
			rm -f "$mu_path"
			case $mu_path in /etc/systemd/system/*) rmdir "${mu_path%/*}" 2>/dev/null; systemctl daemon-reload ;; esac
			;;
		esac
	done <<EOF
$mu_list
EOF
	return 0
}

# the host changes a manifest names, as `kind key=value…` lines (our own format)
mf_host_of() {
	sed -n 's/.*"host":\[\(.*\)\]}$/\1/p' "$1" | sed 's/},{/}\n{/g' |
		sed -n 's/^{"kind":"\([^"]*\)"\(.*\)}$/\1\2/p' | sed 's/,"\([^"]*\)":"\([^"]*\)"/ \1=\2/g'
}

# The last lines a unit's start that failed printed: its own invocation's, read right after it (Restart=always begins the next
# one 3 s on), never what the build before printed as it stopped (B10 review F4). By the invocation id, not a cursor: before
# systemd 253, --after-cursor with a match skips the first entry that matches (Debian 12's 252 showed nothing). systemctl
# returns as the server exits, often before journald has read its last line from the stream: up to ~2 s are waited for one
inst_start_lines() {  # inst_start_lines <unit>
	isl_id=$(systemctl show -p InvocationID --value "$1" 2>/dev/null)
	[ -n "$isl_id" ] || return 0
	isl_n=0
	while :; do
		isl_l=$(journalctl _SYSTEMD_INVOCATION_ID="$isl_id" -n 3 -o cat --no-pager 2>/dev/null)
		[ -z "$isl_l" ] && [ "$isl_n" -lt 10 ] || break
		isl_n=$((isl_n + 1))
		sleep 0.2
	done
	printf '%s\n' "$isl_l" | run_redact | tr '\n' ' '
}

# An instance of ours serves (create's and update's verify): its unit active, its UDP and web ports held by its own pid alone
# (SO_REUSEADDR makes a bind prove nothing), its interface up, its panel answering on 127.0.0.1 where curl is. Prints why
# not, or nothing.
inst_verify() {  # inst_verify <unit, or docker:<container>> <udp> <web> <iface> <secret path>
	iv_unit=$1 iv_udp=$2 iv_web=$3 iv_iface=$4 iv_secret=$5
	# (a container's server binds its ports after `docker run` returned: it is given 20 s; a unit's start returned on its
	# READY=1, sent once they are bound)
	iv_patience=0
	case $iv_unit in
	docker:*)
		iv_c=${iv_unit#docker:} iv_patience=20
		[ "$(docker inspect -f '{{.State.Running}}' "$iv_c" 2>/dev/null)" = true ] || { echo "its container $iv_c is not running"; return 0; }
		iv_pid=$(docker inspect -f '{{.State.Pid}}' "$iv_c" 2>/dev/null)
		;;
	*)
		[ "$(systemctl is-active "$iv_unit")" = active ] || { echo "$iv_unit is not active"; return 0; }
		iv_pid=$(systemctl show -p MainPID --value "$iv_unit")
		;;
	esac
	for iv_check in "u $iv_udp UDP" "t $iv_web TCP"; do
		iv_p=${iv_check%% *} iv_rest=${iv_check#* }
		iv_port=${iv_rest%% *} iv_name=${iv_rest#* }
		iv_waited=0
		while :; do
			iv_holders=$(ss -H -l"$iv_p"np "( sport = :$iv_port )" 2>/dev/null | sed -n 's/.*pid=\([0-9]*\).*/\1/p' | sort -u | tr '\n' ' ')
			[ "$iv_holders" != "$iv_pid " ] || break
			[ $iv_waited -lt $iv_patience ] || { echo "$iv_name $iv_port is held by pids ${iv_holders:-none} (ours: $iv_pid)"; return 0; }
			sleep 1
			iv_waited=$((iv_waited + 1))
		done
	done
	ip link show "$iv_iface" >/dev/null 2>&1 || { echo "the server made no $iv_iface"; return 0; }
	command -v curl >/dev/null 2>&1 || return 0
	# the secret path only on curl's stdin, never in a process's arguments
	iv_try=0
	until printf 'url = "https://127.0.0.1:%s/%s/"\n' "$iv_web" "$iv_secret" |
		curl -sk -K - -o /dev/null -m 3 -w '%{http_code}' 2>/dev/null | grep -qE '^(200|301|302|401)$'; do
		iv_try=$((iv_try + 1))
		[ $iv_try -lt 10 ] || { echo "the panel does not answer on 127.0.0.1:$iv_web"; return 0; }
		sleep 1
	done
}

# the objects a manifest names, as `kind path` lines (our own format: one object per {…})
mf_objects_of() {
	sed -n 's/.*"objects":\[\(.*\)\],"host".*/\1/p' "$1" | sed 's/},{/}\n{/g' |
		sed -n 's/.*"kind":"\([^"]*\)","path":"\([^"]*\)".*/\1 \2/p'
}

# The server's own footprint once it has run (B8 review F4): if it died rather than stopped, its rules tagged with its instance
# (SQC-<ID>_…, every table, v4 and v6) and its forward chain stay; and the host-wide values it sets at every start are put
# back as they were before the switch, unless another csqtt server still runs and needs them
cr_server_undo() {
	inst_sweep "$cr_id"
	# iptables-nft leaves the tables the server's rules made, empty: a table new since the switch and holding no rule goes
	if [ -f "$RUN_DIR/nft-before" ] && command -v nft >/dev/null 2>&1; then
		nft list tables 2>/dev/null | while read -r cs_w cs_fam cs_name; do
			[ "$cs_w" = table ] || continue
			grep -qx "table $cs_fam $cs_name" "$RUN_DIR/nft-before" && continue
			nft list table "$cs_fam" "$cs_name" 2>/dev/null | awk '!/^[ \t]*((table|chain) .*\{|type .*;|\}|)$/ {n++} END {exit n > 0}' &&
				nft delete table "$cs_fam" "$cs_name" 2>/dev/null
		done
	fi
	if [ -f "$RUN_DIR/sysctl-before" ] && ! pgrep -x csqtt-server >/dev/null 2>&1 && ! pgrep -x csqtt >/dev/null 2>&1 &&
		! pgrep -x csqtt25 >/dev/null 2>&1; then
		while IFS='=' read -r cs_key cs_val; do
			[ -z "$cs_key" ] || sysctl -q -w "$cs_key=$cs_val" 2>/dev/null
		done <"$RUN_DIR/sysctl-before"
		# bbr's module, loaded by the server's congestion control: unloaded when it was not loaded before the switch
		grep -qx tcp_bbr "$RUN_DIR/modules-before" 2>/dev/null || modprobe -r tcp_bbr 2>/dev/null
	fi
	return 0
}

# An instance's own iptables objects, by its tag (SQC-<ID>_…, every table, v4 and v6): what its server leaves when it dies
# rather than stops; bounded by the id, never by a manifest (B8 review F4, B11)
inst_sweep() {  # inst_sweep <id>
	is_tag=SQC-$(printf '%s' "$1" | tr 'a-z' 'A-Z')_
	for is_ipt in iptables ip6tables; do
		command -v $is_ipt >/dev/null 2>&1 || continue
		for is_t in filter nat mangle raw; do
			$is_ipt -w 5 -t $is_t -S 2>/dev/null | grep '^-A ' | grep -F -- "$is_tag" | sed 's/^-A /-D /' | while read -r is_rule; do
				eval "$is_ipt -w 5 -t $is_t $is_rule" 2>/dev/null
			done
			$is_ipt -w 5 -t $is_t -S 2>/dev/null | awk -v t="$is_tag" '$1 == "-N" && index($2, t) == 1 {print $2}' | while read -r is_c; do
				$is_ipt -w 5 -t $is_t -F "$is_c" 2>/dev/null
				$is_ipt -w 5 -t $is_t -X "$is_c" 2>/dev/null
			done
		done
	done
	return 0
}

# On a plain iptables box whose INPUT drops, an instance's openings are its unit's own: made at each start (a reboot, a
# restore of the saved rules), taken at each stop, tagged SQC-<ID>_OPEN (§1.5). Writes <state>/open.sh and prints the unit
# lines that run it.
inst_open_sh() {  # inst_open_sh <id> <state dir> <openings: port/proto…>
	io_tag=SQC-$(printf '%s' "$1" | tr 'a-z' 'A-Z')_OPEN
	{
		printf '#!/bin/sh\n# SanityProtocol csqtt: sqc-%s'"'"'s openings in INPUT, run by its unit (P2 B9)\n' "$1"
		printf 'for r in'
		for io_r in $3; do printf ' "-p %s --dport %s"' "${io_r#*/}" "${io_r%/*}"; done
		printf '; do\n'
		# shellcheck disable=SC2016 # the generated script's own variables
		printf '\tif [ "${1:-add}" = add ]; then\n\t\tiptables -w 5 -C INPUT $r -m comment --comment %s -j ACCEPT 2>/dev/null ||\n' "$io_tag"
		# shellcheck disable=SC2016
		printf '\t\t\tiptables -w 5 -I INPUT $r -m comment --comment %s -j ACCEPT\n\telse\n' "$io_tag"
		# shellcheck disable=SC2016
		printf '\t\tiptables -w 5 -D INPUT $r -m comment --comment %s -j ACCEPT 2>/dev/null\n\tfi\ndone\nexit 0\n' "$io_tag"
	} >"$2/open.sh" && chmod 700 "$2/open.sh" || return 1
	printf 'ExecStartPre=-/bin/sh %s/open.sh add\nExecStopPost=-/bin/sh %s/open.sh del\n' "$2" "$2"
}

# an instance's unit
inst_unit_text() {  # inst_unit_text <id> <root> <state> <flags> <open lines> [a [Unit] line: a move's marker condition]
	printf '[Unit]\nDescription=csqtt server sqc-%s (SanityProtocol)\nWants=network-online.target\nAfter=network-online.target\n' "$1"
	[ -z "${6:-}" ] || printf '%s\n' "$6"
	cat <<EOF

[Service]
# no CSQTT_SERVICE_MANAGER: the panel's «Перезапустить» then ends the server, and Restart=always starts it again (the
# systemd route would restart a unit named after the instance, sqc-$1.service, which is not this one)
Type=notify
NotifyAccess=main
WatchdogSec=30
EnvironmentFile=$3/env
ExecStart=$2/current/csqtt-server $4
# an update's record goes the first time a start outside an update run is ready: after a boot the build it went to serves,
# its store is live from then on, and no later run may put the copy from before it back over that (B10 verify N1); while an
# update run lives, its marker in /run keeps the record, which the run settles itself (B10 verify of round 2, V1)
ExecStartPost=-/bin/sh -c '[ -e /run/sanity-csqtt-$1.updating ] || exec rm -f $3/update.pending'
$5
Restart=always
RestartSec=3
LimitNOFILE=1048576

[Install]
WantedBy=multi-user.target
EOF
}

# the host-wide values the server sets at every start (rust-server tokio_io.rs KERNEL_PARAMETERS), saved before the switch
# (accept_redirects follows forwarding: the kernel resets it to !forwarding whenever ip_forward is written)
CR_SERVER_SYSCTLS='net.ipv4.ip_forward net.ipv4.conf.all.accept_redirects net.ipv4.conf.all.rp_filter net.ipv4.conf.default.rp_filter net.core.default_qdisc
net.ipv4.tcp_congestion_control net.ipv4.tcp_sack net.ipv4.tcp_dsack net.ipv4.tcp_reordering net.ipv4.tcp_window_scaling
net.ipv4.tcp_fastopen net.ipv4.tcp_slow_start_after_idle'

# an env value as systemd's EnvironmentFile reads it: a surrounding pair of double quotes taken off and \" \\ unescaped (the
# stock apps' systemd mode quotes their env so); a bare value as it stands
env_unquote() { sed '/^".*"$/ { s/^"//; s/"$//; s/\\\(["\\]\)/\1/g; }'; }

# inst_env <state dir> <key>: an instance's env value as systemd reads it (a moved instance's carries the stock app's lines,
# quoted: every reader goes through here, B12 review F1)
inst_env() { sed -n "s/^$2=//p" "$1/env" 2>/dev/null | head -n 1 | env_unquote; }

# inst_store_read <state dir> <binary>: what <binary> reads of the store (`--read-store`: `CSQTT_RB|main_password|…` escaped by
# the server, `CSQTT_RB|vk_calls|…`), from a copy of it, so the live one is never opened by a second process; nothing when the
# binary cannot read it
inst_store_read() {
	sr_copy=$(mktemp -d) || return 0
	for sr_f in csqtt.db csqtt.db-wal csqtt.db-shm passwords.json passwords.json.imported; do
		[ ! -f "$1/$sr_f" ] || cp -p "$1/$sr_f" "$sr_copy/"
	done
	"$2" --read-store "$sr_copy" 2>/dev/null
	rm -rf "$sr_copy"
}

# inst_env_main_out <state dir> <binary>: the main password taken out of a server's env, its store keeping it (card
# p3-server-envpass). A server sets an env's CSQTT_MAIN_PASSWORD over its store at every start, so a password changed in the
# panel came back at the next one — a run's restart, a reboot, the panel's own restart when it has one; the app's own env never has it (action_create:
# the one-shot deploy-overrides.json), a server made by hand may (alb-onyx's vkcard). Every line systemd reads as that key goes,
# when the store, read as the read-back reads it, holds a main password (the one each start saved there, or the panel's since):
# the next start keeps it. A store that cannot be read (an old binary, none) keeps the line. Prints «out» when it went
INST_MAIN_KEY='^[[:space:]]*\(export[[:space:]][[:space:]]*\)\{0,1\}CSQTT_MAIN_PASSWORD[[:space:]]*='
inst_env_main_out() {
	grep -q "$INST_MAIN_KEY" "$1/env" 2>/dev/null || return 0
	inst_store_read "$1" "$2" | grep -q '^CSQTT_RB|main_password|.' || return 0
	# (its mode and owner kept: the copy first, then written over)
	cp -p "$1/env" "$1/env.new" && sed "/$INST_MAIN_KEY/d" "$1/env" >"$1/env.new" && mv -f "$1/env.new" "$1/env" ||
		{ rm -f "$1/env.new"; return 0; }
	echo out
}

# ── the move (P2 B12, P2-PLAN §1.7): create's run taking a stock install's place through one marker. Our unit carries
# ConditionPathExists=<state>/moved and a drop-in on the stock unit its negation: renaming the marker into place moves the
# box from theirs to ours, and a reboot at any instant starts exactly one of the two ──────────────────────────────────────
# what is copied from the stock config dir once its server is stopped (consistent then): the store, its certificate (the
# panel's pin stays), a one-shot overrides file it had not yet consumed (B6)
MV_STORE='csqtt.db csqtt.db-wal csqtt.db-shm passwords.json passwords.json.imported web_cert.pem web_key.pem deploy-overrides.json'
# A stock container's restart policy and whether it ran, as the first move that touched it found them (P2 B13b): its `no` and
# its stop outlive a reboot by themselves, so this record does too: outside the state dir (an undo removes that first), synced
# before the container is touched, never written over while it stands, read by every later run that puts the container back
# and removed only once it is back, or gone (B13b review F2)
MV_STOCK=/var/lib/sanityprotocol/stock-

mv_line() {  # mv_line <key> <fallback>: the stock env's line for <key>, its value as it stands (quoted or not), or <fallback>
	ml_v=$(sed -n "s/^\(export \)\{0,1\}$1=//p" "$cr_mv_store/csqtt.env" 2>/dev/null | head -n 1)
	[ -n "$ml_v" ] || ml_v=$2
	[ -z "$ml_v" ] || printf '%s=%s\n' "$1" "$ml_v"
}

mv_secret() { inst_env "$cr_state" CSQTT_WEB_SECRET_PATH; }

# the move's end, in the plan's order: our unit without its condition (a marker gone later must never skip it at a boot), the
# stock install's objects through the foreign removal (its store kept: DE-T3), its drop-in, the marker last
mv_finish() {
	run_phase finish 90
	# (in Docker no unit carries the marker's condition: its container runs with its restart policy, P2 B13b)
	if [ $cr_docker = 0 ]; then
		sed '/^ConditionPathExists=/d' "/etc/systemd/system/$cr_unit" >"/etc/systemd/system/$cr_unit.new" &&
			mv -f "/etc/systemd/system/$cr_unit.new" "/etc/systemd/system/$cr_unit" ||
			run_result failed-not-rolled-back "cannot write $cr_unit without its marker condition" "«Починить»: it serves while the marker stays"
	fi
	systemctl daemon-reload
	for cr_u in $(plan move_units | tr , ' '); do fr_stop_unit "$cr_u"; done
	fr_take move_ 0
	if [ -n "$cr_mv_unit" ]; then
		rm -f "/etc/systemd/system/$cr_mv_unit.d/sanity-move.conf"
		rmdir "/etc/systemd/system/$cr_mv_unit.d" 2>/dev/null
		MF_OBJECTS=$(printf '%s\n' "$MF_OBJECTS" | grep -v "^file /etc/systemd/system/$cr_mv_unit.d/sanity-move.conf\$")
	fi
	# the stock store stays (DE-T3), marked as moved: its leftovers get «Удалить остатки» alone, never a second move onto this
	# instance's ports (B12 review F5)
	[ ! -d "$cr_mv_store" ] || printf 'sqc-%s\n' "$cr_id" >"$cr_mv_store/.sanity-moved"
	systemctl daemon-reload
	mf_write
	rm -f "$cr_state/stock-ran" "$cr_state/moved"
}

# mv_container_back: a stock Docker install's container as its record says the first move found it: its restart policy back,
# started again if it ran; the record goes only once both are done, so a run cut before that leaves it for the next (P2 B13b,
# review F2). Nothing without a record: nothing of the container was touched
mv_container_back() {
	[ -n "$cr_mv_ctr" ] && [ -s "$MV_STOCK$cr_mv_ctr" ] || return 0
	mc_pol=$(sed -n 1p "$MV_STOCK$cr_mv_ctr") mc_ran=$(sed -n 2p "$MV_STOCK$cr_mv_ctr")
	case $mc_pol in no | always | unless-stopped | on-failure | on-failure:[0-9]*) ;; *) return 0 ;; esac
	run_cmd docker update --restart="$mc_pol" "$cr_mv_ctr" || return 0
	[ "$mc_ran" != 1 ] || run_cmd docker start "$cr_mv_ctr" || return 0
	rm -f "$MV_STOCK$cr_mv_ctr"
	sync
	return 0
}

# A move cut off after its switch (a reboot, a kill): the marker holds ours as the box's server. Serving, the move is finished;
# not, the box goes back to the stock install, which was never changed, and ours stays as a kept store «Восстановить» knows:
# it may have served its clients since, so nothing of it is deleted
mv_settle() {
	run_phase recover 8
	: >"$RUN_DIR/switching"
	# (the stock server is started again only if it ran when the move stopped it: B12 review F4)
	cr_mv_ran=0
	[ ! -f "$cr_state/stock-ran" ] || cr_mv_ran=1
	# (what the cut run's manifest names, only as far as it is the instance's own: the guard)
	MF_OBJECTS=$(mf_objects_of "$MF" | mf_objects_ours "$cr_id")
	MF_HOST=$(mf_host_of "$MF" | in_unit=$cr_unit in_state=$cr_state in_ports=$cr_open inst_ours_only "$cr_id")
	# ours as the cut run made it: its unit, or in Docker its container, made from its docker file when the cut came first (P2 B13b)
	cr_docker=0 ms_check=$cr_unit
	if [ -f "$cr_state/docker" ]; then
		cr_docker=1 ms_ctr=$(sed -n 's/^# docker //p' "$cr_state/docker")
		ms_check=docker:$ms_ctr
		if [ "$(docker inspect -f '{{.State.Running}}' "$ms_ctr" 2>/dev/null)" != true ]; then
			if docker container inspect "$ms_ctr" >/dev/null 2>&1; then
				run_cmd docker start "$ms_ctr"
			else
				ms_fw=none
				[ ! -f "$cr_state/open.sh" ] || ms_fw=iptables
				printf '%s\n' "$MF_OBJECTS" | grep -qxF "container $ms_ctr" || mf_add container "$ms_ctr"
				# shellcheck disable=SC2046 # the instance's own flags
				run_cmd dk_run "$ms_ctr" "$(sed -n 's/^# image //p' "$cr_state/docker")" "$cr_state" "$ms_fw" \
					$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "$cr_state/docker" | head -n 1)
			fi
		fi
	else
		systemctl is-active --quiet "$cr_unit" || run_cmd systemctl start "$cr_unit"
	fi
	cr_why=$(inst_verify "$ms_check" "$cr_udp" "$cr_web" "$cr_iface" "$(mv_secret)")
	if [ -z "$cr_why" ]; then
		# (a kept store's lines a settle cut off before had written: ours serves, so it is live)
		rm -f "$cr_state/unit.saved"
		mv_finish
		run_phase "done" 100
		run_result ok "" "the move cut off before is finished: read the connection back"
	fi
	if [ $cr_docker = 1 ]; then
		# (kept as a Docker removal keeps it: the docker file's lines in unit.saved, the file itself gone, P2 B13b)
		docker stop -t 15 "$ms_ctr" >/dev/null 2>&1
		{ printf '# release %s\n' "$(sed -n 's/^# image sanity-csqtt://p' "$cr_state/docker")"; cat "$cr_state/docker"; } >"$cr_state/unit.saved.new"
	else
		systemctl stop "$cr_unit" 2>/dev/null
		{ printf '# release %s\n' "$(basename "$(readlink "$cr_root/current" 2>/dev/null)" 2>/dev/null)"
			sed '/^ConditionPathExists=/d' "/etc/systemd/system/$cr_unit"; } >"$cr_state/unit.saved.new"
	fi
	mv -f "$cr_state/unit.saved.new" "$cr_state/unit.saved"
	# the marker before the docker file: a settle cut off from here leaves a kept store, never a second settle that reads ours as
	# a unit and writes its lines over unit.saved (B13b review F2)
	rm -f "$cr_state/moved"
	sync
	rm -f "$cr_state/docker" "$cr_state/stock-ran"
	MF_OBJECTS=$(printf '%s\n' "$MF_OBJECTS" | grep -v "^dir $cr_state\$")
	mf_undo
	inst_sweep "$cr_id"
	MF_HOST=$(printf '%s\n' "$MF_HOST" | grep -v '^sysctl ')
	host_undo
	MF_OBJECTS="dir $cr_state" MF_HOST=''
	mf_write
	systemctl daemon-reload
	[ -z "$cr_mv_unit" ] || [ $cr_mv_ran = 0 ] || run_cmd systemctl start "$cr_mv_unit"
	mv_container_back
	run_result failed-rolled-back "the move cut off before does not serve: $cr_why" \
		"the stock install is back as it was; the new instance's store is kept («Восстановить» brings it back)"
}

# ── Docker mode (P2 B13a; APP-PLAN §6.11; P2-PLAN §1.8): our image made on the box from a pinned root filesystem and our
# core, never pulled; the container on the host's network with NET_ADMIN and the TUN, never privileged ──────────────────────
# The image's entrypoint: the host's iptables backend (SANITY_IPTABLES: legacy or nft; Alpine defaults to nft, which on a
# legacy host puts rules where the kernel's path does not look), the instance's INPUT openings on a box whose INPUT is closed
# (SANITY_OPEN, its open.sh, at every start as its unit would run it), then the server in place of this shell
dk_entrypoint() {
	cat <<'EOF'
#!/bin/sh
case ${SANITY_IPTABLES:-nft} in legacy) m=xtables-legacy-multi ;; *) m=xtables-nft-multi ;; esac
for t in iptables iptables-save iptables-restore ip6tables ip6tables-save ip6tables-restore; do ln -sf "$m" "/usr/sbin/$t"; done
[ -z "${SANITY_OPEN:-}" ] || sh "$SANITY_OPEN" add
# an update's record from an earlier boot goes once this server holds its port, seen twice 5 s apart, as a unit's ExecStartPost
# drops it after READY=1; a record of this boot is its run's own, and a build that never serves leaves it for the next run's
# rollback (P2 B13c verify N1)
d='' u='' w=''
for a in "$@"; do
	case $w in --config-dir) d=$a ;; --listen) u=${a##*:} ;; esac
	w=$a
done
r=$d/update.pending b=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
if [ -n "$d" ] && [ -n "$u" ] && [ -f "$r" ]; then
	(
		h=0 n=0
		while [ $n -lt 120 ] && [ -f "$r" ] && [ "$(sed -n 's/^boot=//p' "$r")" != "$b" ]; do
			sleep 5
			n=$((n + 1))
			if netstat -lnup 2>/dev/null | grep -q ":$u .*/csqtt-server"; then h=$((h + 1)); else h=0; fi
			[ $h -lt 2 ] || { rm -f "$r"; break; }
		done
	) </dev/null >/dev/null 2>&1 &
fi
exec "$@"
EOF
}

# the host's own iptables backend, as its iptables names itself (the one Docker's own rules went to)
dk_backend() { case $(iptables -V 2>/dev/null) in *legacy*) echo legacy ;; *) echo nft ;; esac; }

# dk_image_rm <tag>: one of our images, gone when nothing needs it: an instance's image while no container uses it (Docker
# refuses then: its own count), the root filesystem's while no image of ours is built from it (Docker would untag a parent
# all the same: the zoo, docker.io 24.0.7)
dk_image_rm() {
	case $1 in
	sanity-csqtt-rootfs:*)
		# (built on it: its one layer is their first; another root filesystem's images, after an update to a newer pin, do not
		# keep it: P2 B13c)
		di_layer=$(docker image inspect -f '{{index .RootFS.Layers 0}}' "$1" 2>/dev/null) || return 0
		for di_i in $(docker images -q sanity-csqtt 2>/dev/null); do
			[ "$(docker image inspect -f '{{index .RootFS.Layers 0}}' "$di_i" 2>/dev/null)" != "$di_layer" ] || return 0
		done
		docker image rm "$1" >/dev/null 2>&1
		;;
	sanity-csqtt:*) docker image rm "$1" >/dev/null 2>&1 ;;
	esac
	return 0
}

# every root filesystem image of ours through dk_image_rm: each goes once no image of ours stands on it (after an update
# across a pin change the older one is named nowhere any more: B13c review F1)
dk_rootfs_sweep() {
	for dr_t in $(docker images --format '{{.Repository}}:{{.Tag}}' sanity-csqtt-rootfs 2>/dev/null); do dk_image_rm "$dr_t"; done
	return 0
}

# the last lines a container wrote, for a result's cause
dk_lines() { docker logs --tail 5 "$1" 2>&1 | tr '\n' ' ' | cut -c1-300; }

# dk_answers: Docker runs and answers. A stopped one is not asked: its socket would start it, with every container that has a
# restart policy
dk_answers() { systemctl is-active --quiet docker.service && timeout 20 docker info >/dev/null 2>&1; }

# dk_daemon: Docker running now and enabled at boot, so its restart policy brings our container back after a reboot (§6.11
# rule 6); each, when it was not so, is this run's host change: undone if the run fails, kept by a removal (others may rely
# on it by then)
dk_daemon() {
	if ! systemctl is-enabled --quiet docker.service 2>/dev/null; then
		host_add service-enabled unit=docker.service
		run_cmd systemctl enable docker.service || cr_fail "Docker could not be enabled at boot"
	fi
	if ! systemctl is-active --quiet docker.service; then
		host_add service-started unit=docker.service
		run_cmd systemctl start docker.service || cr_fail "Docker did not start: $(inst_start_lines docker.service)"
	fi
	docker info >/dev/null 2>&1 || cr_fail "Docker does not answer" "check Docker on the box"
}

# dk_rootfs <sha256> <url>: the root filesystem image, sanity-csqtt-rootfs:<sha8>, as Docker has it, or imported from the
# client's upload or from <url> (the release's), its sha256 checked first (C3)
dk_rootfs() {
	dr_tag=sanity-csqtt-rootfs:$(printf '%.8s' "$1")
	docker image inspect "$dr_tag" >/dev/null 2>&1 && return 0
	if [ ! -f "$RUN_DIR/rootfs" ]; then
		[ -n "$2" ] || cr_fail "the root filesystem is not on the box, and none was uploaded or is to be fetched" "check again: the app then brings it"
		if command -v curl >/dev/null 2>&1; then
			run_cmd curl -fsSL --retry 2 --connect-timeout 15 --max-time 300 -o "$RUN_DIR/rootfs" "$2"
		else
			run_cmd wget -q -T 30 -O "$RUN_DIR/rootfs" "$2"
		fi || cr_fail "cannot fetch the root filesystem from $2" "check again: the app then brings it itself"
	fi
	[ "$(sha256sum "$RUN_DIR/rootfs" | cut -d' ' -f1)" = "$1" ] || cr_fail "the root filesystem is damaged" "try again"
	mf_add image "$dr_tag"
	run_cmd docker import "$RUN_DIR/rootfs" "$dr_tag" || cr_fail "Docker would not import the root filesystem"
	rm -f "$RUN_DIR/rootfs"
}

# dk_image <rootfs tag> <image tag> <core>: our core and the entrypoint on the root filesystem, built with no network (no
# registry, no mirror: §6.11 rule 1), as Docker has it or made now. Both live under /opt/sanityprotocol in the image (P2-PLAN
# §1.5): an old app's cleanup removes any container whose command holds /usr/local/bin/csqtt (2.1.9's deploy.sh)
dk_image() {
	docker image inspect "$2" >/dev/null 2>&1 && return 0
	di_ctx=$RUN_DIR/image
	{ mkdir -p "$di_ctx" && install -m 755 "$3" "$di_ctx/csqtt-server" && dk_entrypoint >"$di_ctx/sanity-entrypoint" &&
		chmod 755 "$di_ctx/sanity-entrypoint" &&
		printf 'FROM %s\nCOPY csqtt-server /opt/sanityprotocol/csqtt-server\nCOPY sanity-entrypoint /opt/sanityprotocol/entrypoint\nENTRYPOINT ["/opt/sanityprotocol/entrypoint"]\n' \
			"$1" >"$di_ctx/Dockerfile"; } || cr_fail "cannot lay out the image's files"
	mf_add image "$2"
	run_cmd docker build -q --network none -t "$2" "$di_ctx" || { rm -rf "$di_ctx"; cr_fail "Docker would not build the image"; }
	rm -rf "$di_ctx"
}

# dk_run <container> <image> <state dir> <firewall mode> <flags…>: the instance's container, started. Its restart policy
# brings it back with Docker after a reboot or a crash (M-2: the server's own watchdog exits a stuck process); its logs
# rotate (Docker's local driver); its store and env are the state dir, mounted at its own path
dk_run() {
	dn_c=$1 dn_img=$2 dn_state=$3 dn_open=''
	[ "$4" != iptables ] || dn_open=$3/open.sh
	shift 4
	# (DK_DO=create: made and not started, a convert's)
	# shellcheck disable=SC2086 # docker's own words
	docker ${DK_DO:-run -d} --name "$dn_c" --restart unless-stopped --network host --cap-add NET_ADMIN --device /dev/net/tun \
		--log-driver local --env-file "$dn_state/env" -e "SANITY_IPTABLES=$(dk_backend)" -e "SANITY_OPEN=$dn_open" \
		-v "$dn_state:$dn_state" --label "net.sanityprotocol.csqtt.instance=$dn_c" "$dn_img" /opt/sanityprotocol/csqtt-server "$@"
}

# the name the owner gave a server (card p3-server-title): the file `title` of its state dir, base64url of the name's UTF-8 as the
# app encodes it (ServerTitle.kt), so no shell and no line here ever holds what was typed. None: no file
title_ok() { case $1 in *[!A-Za-z0-9_-]*) return 1 ;; esac; [ ${#1} -le 400 ]; }
title_put() {  # title_put <state dir> <encoded name, or ''>
	if [ -z "$2" ]; then rm -f "$1/title"; return; fi
	printf '%s\n' "$2" >"$1/title.new" && mv -f "$1/title.new" "$1/title" || { rm -f "$1/title.new"; return 1; }
}

action_create() {
	cr_id=$(plan id) cr_iface=$(plan iface) cr_subnet=$(plan subnet) cr_udp=$(plan udp) cr_web=$(plan web)
	cr_slot=$(plan slot) cr_bind=$(plan web_bind) cr_version=$(plan version) cr_sha=$(plan core_sha)
	case $cr_id in [0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) ;; *) run_result failed-cleaned "bad instance id $cr_id" "update the app" ;; esac
	# the two addresses («Адрес подключения», «Адрес панели»: CREATE-NEW-PLAN §1.3) are typed by the user and land in the env
	# file systemd and Docker read: an address or a name's characters only
	case "$(plan public_ip)$(plan panel_host)$(plan own_ip)" in *[!A-Za-z0-9.:_-]*) run_result failed-cleaned "the plan's address is no address" "update the app" ;; esac
	title_ok "$(plan title)" || run_result failed-cleaned "the plan's title is not encoded" "update the app"
	cr_root=/opt/sanityprotocol/csqtt/$cr_id cr_state=/var/lib/sanityprotocol/csqtt/$cr_id
	cr_unit=sanity-csqtt-$cr_id.service
	cr_release=$cr_root/releases/$cr_version-$(printf '%.8s' "$cr_sha")
	MF=$cr_state/manifest.json MF_ID=$cr_id MF_OBJECTS='' MF_HOST=
	# the parents this run makes are its own, never the manifest's (another instance may come to share them): removed when
	# the run is undone and they are empty
	cr_parents=
	for cr_d in /opt/sanityprotocol /opt/sanityprotocol/csqtt /var/lib/sanityprotocol/csqtt; do
		[ -e "$cr_d" ] || cr_parents="$cr_d $cr_parents"
	done
	# a move (P2 B12, §1.7): the stock install this instance takes the place of, its role, its server unit (none when its unit
	# is gone, B2) and its config dir; all empty for a plain create
	cr_mv_role=$(plan move_role) cr_mv_unit=$(plan move_unit) cr_mv_store=$(plan move_store) cr_mv_ctr=$(plan move_container)
	cr_move=0 cr_mv_stopped=0 cr_mv_ran=0
	[ -z "$cr_mv_role" ] || cr_move=1
	# Docker mode (P2 B13a): the instance a container, sanity-csqtt-<id>, its image ours; a move into it is B13b's
	cr_docker=0 cr_ctr=sanity-csqtt-$cr_id
	[ "$(plan mode)" != docker ] || cr_docker=1
	action_cleanup() {
		# a move undone: its marker goes first, so a reboot from here on starts the stock install alone (B12 review F3)
		if [ $cr_move = 1 ] && [ -f "$cr_state/moved" ]; then
			rm -f "$cr_state/moved"
			sync
		fi
		mf_undo
		# the server's own footprint back to before the switch, then our host changes back to before this run
		[ ! -e "$RUN_DIR/switching" ] || cr_server_undo
		host_undo
		for cr_d in $cr_parents; do rmdir "$cr_d" 2>/dev/null; done
		# a move undone: the stock install as it was, never changed (its drop-in went with the objects above), its server
		# started again if it ran when the move stopped it (B12 review F4)
		if [ "$cr_mv_stopped" = 1 ] && [ -n "$cr_mv_unit" ] && [ $cr_mv_ran = 1 ]; then
			systemctl daemon-reload
			run_cmd systemctl start "$cr_mv_unit"
		fi
		# (a stock container as its record says, whichever run wrote it: one an earlier move left at `no` included)
		[ $cr_move = 0 ] || mv_container_back
		return 0
	}
	cr_fail() { action_cleanup; run_result failed-cleaned "$1" "${2:-check again}"; }
	cr_flags="--listen 0.0.0.0:$cr_udp --web-port $cr_web --config-dir $cr_state --instance sqc-$cr_id --iface $cr_iface"
	cr_flags="$cr_flags --tun-addr ${cr_subnet%.0/24}.1/24 --instance-slot $cr_slot"
	[ -z "$cr_bind" ] || cr_flags="$cr_flags --web-bind $cr_bind"
	# (in a container /proc/sys is read-only: the host's values are this run's own host phase, as for a unit)
	[ $cr_docker = 0 ] || cr_flags="$cr_flags --host-tuning off"
	cr_open="$cr_udp/udp"
	[ "$cr_bind" = 127.0.0.1 ] || cr_open="$cr_open $cr_web/tcp"

	# stage: nothing is made until the box and the binary have answered, and every object the manifest will name is new, so
	# undoing this run can remove only what it made
	run_phase stage 10
	if [ $cr_move = 1 ]; then
		# every stock object the move will take, in its role's namespace, before anything changes
		fr_validate "$cr_mv_role" move_
		fr_ok "$cr_mv_role" store "$cr_mv_store" || run_result failed-cleaned "$cr_mv_store is not the stock $cr_mv_role store" "update the app"
		[ -z "$cr_mv_unit" ] || fr_ok "$cr_mv_role" unit "$cr_mv_unit" ||
			run_result failed-cleaned "$cr_mv_unit is not the stock $cr_mv_role unit" "update the app"
		[ -z "$cr_mv_ctr" ] || fr_ok "$cr_mv_role" container "$cr_mv_ctr" ||
			run_result failed-cleaned "$cr_mv_ctr is not the stock $cr_mv_role container" "update the app"
		aside_check
		aside_from "$(plan resume_of)"
		# a run that continues none and finds the stock container running: it serves again since the move that was cut off, and its
		# record is no longer how it is. This run leaves it as it finds it, whether it ends here or after its switch
		[ -z "$cr_mv_ctr" ] || [ "$(plan resume)" = 1 ] || [ "$(docker inspect -f '{{.State.Running}}' "$cr_mv_ctr" 2>/dev/null)" != true ] ||
			rm -f "$MV_STOCK$cr_mv_ctr"
		[ ! -f "$cr_state/moved" ] || mv_settle
		# a stock container gone since the inspection (another phone's move took it) is no move to make: a unit's is run_recheck's
		# expect_unit (P2 B13b)
		[ -z "$cr_mv_ctr" ] || docker container inspect "$cr_mv_ctr" >/dev/null 2>&1 ||
			run_result failed-cleaned "the stock container $cr_mv_ctr is gone since the check" "check again"
	fi
	if [ -e "$cr_state" ] || [ -e "$cr_root" ] || [ -e "/etc/systemd/system/$cr_unit" ]; then
		# «Продолжить» undoes only what the run it continues made and left with no result: never a finished instance (whose
		# store holds its clients), never one a later run made (B8 verify F8)
		cr_of=$(plan resume_of)
		cr_made_by=$(sed -n 's/.*"run":"\([^"]*\)".*/\1/p' "$cr_state/manifest.json" 2>/dev/null)
		if [ "$(plan resume)" = 1 ] && [ -n "$cr_of" ] && [ "$cr_made_by" = "$cr_of" ] && [ -f "$RUNS/$cr_of/log" ] &&
			[ ! -s "$RUNS/$cr_of/result" ] && ! grep -q '^CSQTT_RESULT|' "$RUNS/$cr_of/log"; then
			# «Продолжить» (B8 review F1): an earlier run of this plan was cut off; what its manifest names goes (its server
			# stopped, its rules with it), and the create runs again from the start with this run's credentials
			MF_OBJECTS=$(mf_objects_of "$cr_state/manifest.json" | mf_objects_ours "$cr_id")
			MF_HOST=$(mf_host_of "$cr_state/manifest.json" | in_unit=$cr_unit in_state=$cr_state in_ports=$cr_open inst_ours_only "$cr_id")
			[ ! -f "$cr_state/stock-ran" ] || cr_mv_ran=1
			# the images that run made (pinned, the same again) stay for this one, its own to take if it fails (P2 B13a review F1)
			cr_kept_images=$(printf '%s\n' "$MF_OBJECTS" | grep '^image ')
			MF_OBJECTS=$(printf '%s\n' "$MF_OBJECTS" | grep -v '^image ')
			# the floors are the box's: while another instance of ours stands, they stay (it may have skipped what this one set)
			for cr_m in /var/lib/sanityprotocol/csqtt/*/manifest.json; do
				[ -f "$cr_m" ] && [ "$cr_m" != "$cr_state/manifest.json" ] || continue
				MF_HOST=$(printf '%s\n' "$MF_HOST" | grep -v '^sysctl ')
				break
			done
			run_cmd systemctl stop "$cr_unit"
			# the copy that run was to start from (card p3-backup), out of the state dir before it goes
			if [ -s "$cr_state/restore-in" ] && [ -s "$cr_state/restore-key" ]; then
				# (moved: a full disk must not leave neither)
				printf 'backup_key=%s\n' "$(cat "$cr_state/restore-key")" >>"$RUN_DIR/secrets" && mv -f "$cr_state/restore-in" "$RUN_DIR/backup" ||
					run_result failed-cleaned "cannot write $RUN_DIR/secrets" "check again"
			fi
			mf_undo
			cr_server_undo
			host_undo
			MF_OBJECTS=$cr_kept_images MF_HOST=''
			# a move cut off before its switch: the stock server it stopped serves again until this run stops it in turn (one
			# that did not run stays as it was, B12 review F4)
			if [ $cr_move = 1 ] && [ -n "$cr_mv_unit" ] && [ $cr_mv_ran = 1 ] && ! systemctl is-active --quiet "$cr_mv_unit"; then
				systemctl daemon-reload
				run_cmd systemctl start "$cr_mv_unit"
			fi
			# (its container as the first move found it, P2 B13b)
			[ $cr_move = 0 ] || mv_container_back
		elif [ "$(plan resume)" = 1 ]; then
			run_result failed-cleaned "sqc-$cr_id is not what run ${cr_of:-?} left: it was finished or made again since (run ${cr_made_by:-?})" \
				"check again; to use it, «Подключиться»"
		else
			run_result failed-cleaned "sqc-$cr_id exists already: an earlier run of this plan was cut off" \
				"continue it («Продолжить»), or check again"
		fi
	fi
	# a slot another instance of ours took since the plan (a second phone's create) would share its policy table and mark
	for cr_u in /etc/systemd/system/sanity-csqtt-*.service /var/lib/sanityprotocol/csqtt/*/docker; do
		[ -f "$cr_u" ] && [ "$cr_u" != "$cr_state/docker" ] || continue
		if sed -n 's/^ExecStart=//p' "$cr_u" | grep -qE -- "--instance-slot $cr_slot( |\$)"; then
			cr_who=${cr_u##*/}
			[ "$cr_who" != docker ] || cr_who=sanity-csqtt-$(basename "${cr_u%/docker}")
			run_result failed-cleaned "slot $cr_slot is now $cr_who's" "check again: the app proposes another slot"
		fi
	done
	[ "$(sha256sum "$RUN_DIR/core" 2>/dev/null | cut -d' ' -f1)" = "$cr_sha" ] || cr_fail "the uploaded core is damaged" "try again"
	# its own answer with the flags this unit uses: an unknown flag or value fails here, not in a crash loop (M-129)
	# shellcheck disable=SC2086 # the flags are words of ours
	cr_said=$("$RUN_DIR/core" $cr_flags --version 2>&1 | head -n 1)
	[ "$cr_said" = "csqtt $cr_version CSQTT-WIRE-3" ] || cr_fail "the core does not run here: $cr_said" "check the box's architecture"
	# the owner's own certificate (card p3-own-cert), judged before anything is made
	if [ -n "$(plan cert_from)$(plan cert_key)" ]; then
		cert_judge "$RUN_DIR/core" "$(plan cert_from)" "$(plan cert_key)" "$(plan panel_host)" || cr_fail "the core cannot check the certificate" "update the app"
		[ -z "$cj_why" ] || cr_fail "own certificate, $cj_why" ""
	fi
	# the TUN and the NAT the server needs, tried for real (M-130), as inspect.sh does: in a network namespace of their own
	# where the box allows one, so what they make goes with it (iptables-nft's nat table included); else undone here
	cr_probe=sqcp$cr_id
	cr_ns=0
	unshare -n true 2>/dev/null && cr_ns=1
	cr_in_ns() { if [ $cr_ns = 1 ]; then unshare -n "$@"; else "$@"; fi; }
	run_cmd cr_in_ns ip tuntap add mode tun name "$cr_probe" || cr_fail "this box cannot make a TUN interface" "ask the hoster to enable TUN/TAP"
	[ $cr_ns = 1 ] || ip link del "$cr_probe" 2>/dev/null
	host_iptables
	# shellcheck disable=SC2016 # expanded by the sh that runs it, with the chain as $1
	run_cmd cr_in_ns sh -c 'iptables -w 5 -t nat -N "$1" && iptables -w 5 -t nat -A "$1" -j MASQUERADE &&
		iptables -w 5 -t mangle -N "$1" && iptables -w 5 -t mangle -A "$1" -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu' \
		sh "$cr_probe" || cr_nat=failed
	if [ $cr_ns = 0 ]; then
		for cr_t in nat mangle; do iptables -w 5 -t $cr_t -F "$cr_probe" 2>/dev/null; iptables -w 5 -t $cr_t -X "$cr_probe" 2>/dev/null; done
	fi
	[ "${cr_nat:-}" != failed ] || cr_fail "this box's iptables cannot NAT (see the step's output)" "ask the hoster to enable NAT (iptable_nat, xt_TCPMSS)"
	# the firewall the openings go through, known before the unit is written (a plain iptables box's are the unit's own)
	cr_fw=$(host_fw_mode)
	run_safe_point

	mkdir -p "${cr_state%/*}" || cr_fail "cannot make ${cr_state%/*}"
	mf_add dir "$cr_state"
	mkdir -m 700 "$cr_state" || cr_fail "cannot make $cr_state"
	mf_write
	title_put "$cr_state" "$(plan title)" || cr_fail "cannot write $cr_state/title"
	# from a copy (card p3-backup): it stays here until the run ends well, for a «Продолжить» after a reboot. Without it nothing
	# is made: an empty server in place of the one asked for would look like clients lost
	if [ "$(plan backup)" = 1 ]; then
		cr_key=$(sed -n 's/^backup_key=//p' "$RUN_DIR/secrets")
		[ -s "$RUN_DIR/backup" ] && [ -n "$cr_key" ] || cr_fail "the copy is not on the box any more" "choose the file again"
		install -m 600 "$RUN_DIR/backup" "$cr_state/restore-in" && (umask 077 && printf '%s\n' "$cr_key" >"$cr_state/restore-key") && sync ||
			cr_fail "cannot write $cr_state/restore-in"
		rm -f "$RUN_DIR/backup"
	fi
	# (once the state dir is there, so its manifest names each image and Docker change as it is made: a cut leaves them
	# named for «Продолжить», P2 B13a review F1)
	if [ $cr_docker = 1 ]; then
		# Docker running and enabled, the root filesystem's image, ours from it, and its core asked to run inside it (M-129)
		command -v docker >/dev/null 2>&1 || cr_fail "Docker is not installed here" "check again: systemd is offered"
		dk_daemon
		cr_rootfs=sanity-csqtt-rootfs:$(printf '%.8s' "$(plan rootfs_sha256)")
		cr_image=sanity-csqtt:$cr_version-$(printf '%.8s' "$cr_sha")
		dk_rootfs "$(plan rootfs_sha256)" "$(plan rootfs_url)"
		dk_image "$cr_rootfs" "$cr_image" "$RUN_DIR/core"
		# shellcheck disable=SC2086 # the flags are words of ours
		cr_said=$(docker run --rm --network none "$cr_image" /opt/sanityprotocol/csqtt-server $cr_flags --version 2>&1 | head -n 1)
		[ "$cr_said" = "csqtt $cr_version CSQTT-WIRE-3" ] || cr_fail "the core does not run in its image: $cr_said" "check the box's architecture"
	fi
	mf_add dir "$cr_root"
	mkdir -p "$cr_release" && chmod 755 "$cr_root" "$cr_root/releases" "$cr_release" || cr_fail "cannot make $cr_release"
	install -m 755 "$RUN_DIR/core" "$cr_release/csqtt-server" && ln -sfn "$cr_release" "$cr_root/current" || cr_fail "cannot install the core"
	run_phase "state and unit" 30
	# env (0600): the panel login, its secret path, the public address; never the main password, which env would apply over
	# the store at every start (undoing a change made in the panel): it goes in the one-shot overrides the server consumes.
	# CSQTT_PANEL_HOST is ours (a stock server reads no such key): the address the panel is opened at, which the read-back
	# returns, «Сертификат» certifies and our server names in the certificate it makes when it has none (le_keep's too); it
	# travels with the env through an update, a removal that keeps the store, a restore
	if [ $cr_move = 1 ]; then
		# a move: the stock install's own login, password, secret path and address, each value as its line had it (systemd reads
		# both files alike); one missing (B5) is this plan's new one, which the app shows. Its main password is in its store. A
		# secret path too: none left the panel at the root, where a prober reads it (card p3-panel-no-fingerprint, O10)
		{
			mv_line CSQTT_WEB_USER "$(plan web_user)"
			mv_line CSQTT_WEB_PASS "$(sed -n 's/^web_pass=//p' "$RUN_DIR/secrets")"
			mv_line CSQTT_WEB_SECRET_PATH "$(sed -n 's/^secret_path=//p' "$RUN_DIR/secrets")"
			mv_line CSQTT_PUBLIC_IP "$(plan public_ip)"
			printf 'CSQTT_PANEL_HOST=%s\n' "$(plan panel_host)"
		} >"$cr_state/env" && chmod 600 "$cr_state/env" || cr_fail "cannot write $cr_state/env"
	else
		{
			printf 'CSQTT_WEB_USER=%s\n' "$(plan web_user)"
			sed -n 's/^web_pass=/CSQTT_WEB_PASS=/p; s/^secret_path=/CSQTT_WEB_SECRET_PATH=/p' "$RUN_DIR/secrets"
			printf 'CSQTT_PUBLIC_IP=%s\n' "$(plan public_ip)"
			printf 'CSQTT_PANEL_HOST=%s\n' "$(plan panel_host)"
		} >"$cr_state/env" && chmod 600 "$cr_state/env" || cr_fail "cannot write $cr_state/env"
		cr_main=0 cr_notes=''
		if [ "$(plan backup)" = 1 ]; then
			# the server itself makes its store from the copy, before it runs for the first time; what the owner must know of it
			# comes back as NOTE lines
			(umask 077 && : >"$RUN_DIR/out")
			# shellcheck disable=SC2086 # the flags are words of ours
			CSQTT_PUBLIC_IP=$(plan public_ip) CSQTT_OWN_IP=$(plan own_ip) CSQTT_PANEL_HOST=$(plan panel_host) "$cr_release/csqtt-server" $cr_flags --restore-in >"$RUN_DIR/out" 2>&1 &&
				grep -q '^CSQTT_END|' "$RUN_DIR/out" ||
				cr_fail "the copy is not taken: $(grep -v '^CSQTT_' "$RUN_DIR/out" | tail -n 1 | sed 's/^Error: //')"
			cr_notes=$(grep '^CSQTT_NOTE|' "$RUN_DIR/out")
			! grep -q '^CSQTT_RESTORED|.*main_password=1' "$RUN_DIR/out" || cr_main=1
			rm -f "$RUN_DIR/out"
		fi
		# (the copy's own main password stays: the links of everybody who connects by it name it)
		[ $cr_main = 1 ] || ( umask 077 && printf '{"main_password":"%s"}\n' "$(sed -n 's/^main_password=//p' "$RUN_DIR/secrets" | sed 's/[\\"]/\\&/g')" \
			>"$cr_state/deploy-overrides.json" ) || cr_fail "cannot write the main password"
	fi
	# the owner's own certificate (card p3-own-cert), there before the server's first start; its address is in the env by now
	if [ -n "$(plan cert_from)" ]; then
		cert_from_put "$cr_state" && "$cr_release/csqtt-server" --take-cert "$cr_state" 2>/dev/null | grep -q '^CSQTT_CERT|taken' ||
			cr_fail "own certificate: $(cat "$cr_state/cert_why" 2>/dev/null)" ""
	fi
	cr_open_unit=''
	if [ "$cr_fw" = iptables ]; then
		cr_open_unit=$(inst_open_sh "$cr_id" "$cr_state" "$cr_open") || cr_fail "cannot write $cr_state/open.sh"
	fi
	# a move's unit starts only once the marker is there: until the switch, a boot starts the stock one
	if [ $cr_docker = 1 ]; then
		# what the instance is in Docker, read by its removal, read-back, restart and journal: its container, its images, and
		# its flags on an ExecStart= line, as a unit's (a kept store's flags are then read alike)
		printf '# docker %s\n# image %s\n# rootfs %s\nExecStart=/opt/sanityprotocol/csqtt-server %s\n' "$cr_ctr" "$cr_image" "$cr_rootfs" \
			"$cr_flags" >"$cr_state/docker" || cr_fail "cannot write $cr_state/docker"
	else
		cr_cond=''
		[ $cr_move = 0 ] || cr_cond="ConditionPathExists=$cr_state/moved"
		mf_add unit "/etc/systemd/system/$cr_unit"
		inst_unit_text "$cr_id" "$cr_root" "$cr_state" "$cr_flags" "$cr_open_unit" "$cr_cond" >"/etc/systemd/system/$cr_unit" ||
			cr_fail "cannot write $cr_unit"
		systemctl daemon-reload
	fi
	run_safe_point

	# host: forwarding and the floors (in Docker the server's own tuning too, review F5), then the openings (each recorded as
	# made, undone by a failure from here on)
	run_phase host 45
	if [ $cr_docker = 1 ]; then host_sysctl tuning; else host_sysctl; fi
	host_firewall
	[ "$cr_fw" != iptables ] || host_add iptables-input "ports=$(printf '%s' "$cr_open" | tr ' ' ,)"
	run_safe_point

	# switch: nothing ran before, so it is the start (Type=notify: it returns once the server said READY=1). From here a
	# cancel is refused (D4): the run ends in ok or undoes itself
	run_phase switch 60
	# what the server will set host-wide, as it is now: put back if this run is undone and no other csqtt server runs (F4)
	for cr_k in $CR_SERVER_SYSCTLS; do printf '%s=%s\n' "$cr_k" "$(sysctl -n "$cr_k" 2>/dev/null)"; done >"$RUN_DIR/sysctl-before"
	! command -v nft >/dev/null 2>&1 || nft list tables >"$RUN_DIR/nft-before" 2>/dev/null
	awk '{print $1}' /proc/modules >"$RUN_DIR/modules-before" 2>/dev/null
	: >"$RUN_DIR/switching"
	if [ $cr_move = 1 ]; then
		# the stock unit starts no more once the marker is there (a drop-in on it, this run's object), ours only then
		if [ -n "$cr_mv_unit" ]; then
			cr_mv_dropin=/etc/systemd/system/$cr_mv_unit.d/sanity-move.conf
			mf_add file "$cr_mv_dropin"
			mkdir -p "${cr_mv_dropin%/*}" && printf '[Unit]\nConditionPathExists=!%s/moved\n' "$cr_state" >"$cr_mv_dropin" ||
				cr_fail "cannot write $cr_mv_dropin"
			systemctl daemon-reload
		fi
		[ $cr_docker = 1 ] || run_cmd systemctl enable "$cr_unit" || cr_fail "$cr_unit could not be enabled"
		# the stock server stops (its tagged rules go with a graceful stop); nothing of it may run on outside its unit (M-120).
		# Whether it ran is kept first (a crash loop between two tries counts): an undo starts it again only then (B12 review F4)
		if [ -n "$cr_mv_unit" ]; then
			case $(systemctl is-active "$cr_mv_unit" 2>/dev/null) in
			inactive | failed | '') ;;
			*) cr_mv_ran=1; : >"$cr_state/stock-ran" ;;
			esac
		fi
		# a stock Docker install's container (P2 B13b): its restart policy and whether it ran recorded first (MV_STOCK: synced, kept
		# from an earlier move cut off); the policy set to `no` and the container stopped is its half of the switch (ours runs with
		# `unless-stopped`): a reboot after ours runs starts ours alone, one before leaves neither running and both startable,
		# which «Продолжить» settles
		if [ -n "$cr_mv_ctr" ] && [ ! -s "$MV_STOCK$cr_mv_ctr" ]; then
			cr_mv_pol=$(docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' "$cr_mv_ctr" 2>/dev/null)
			[ -n "$cr_mv_pol" ] || cr_fail "cannot read $cr_mv_ctr's restart policy" "check again"
			cr_mv_cran=0
			[ "$(docker inspect -f '{{.State.Running}}' "$cr_mv_ctr" 2>/dev/null)" != true ] || cr_mv_cran=1
			printf '%s\n%s\n' "$cr_mv_pol" "$cr_mv_cran" >"$MV_STOCK$cr_mv_ctr.new" && mv -f "$MV_STOCK$cr_mv_ctr.new" "$MV_STOCK$cr_mv_ctr" &&
				sync || cr_fail "cannot write $MV_STOCK$cr_mv_ctr"
		fi
		# (the other servers on its port first: one that restarts would take the port between the two. The stock server starts with the
		# box until the marker is there, also one an earlier choice switched off: a power cut in between leaves one that serves)
		if aside_any; then
			[ -z "$cr_mv_unit" ] || aside_keep unit "$cr_mv_unit" || cr_fail "cannot write $RUN_DIR/aside"
			[ -z "$cr_mv_ctr" ] || aside_keep container "$cr_mv_ctr" || cr_fail "cannot write $RUN_DIR/aside"
		fi
		aside_take || cr_fail "another server on this port would not stop" "stop it, then try again"
		cr_mv_stopped=1
		[ -z "$cr_mv_unit" ] || run_cmd systemctl stop "$cr_mv_unit"
		# (beside others set aside its policy goes with the marker below: until then it is the one that starts with the box)
		if aside_any && [ -n "$cr_mv_ctr" ]; then run_cmd docker stop -t 15 "$cr_mv_ctr"; else fr_stop_containers move_; fi ||
			cr_fail "the stock container $cr_mv_ctr would not stop" "stop it, then try again"
		[ -z "$(fr_outside "$cr_mv_role")" ] || cr_fail "the stock $cr_mv_role server runs outside its unit" "stop it, then try again"
		# its store, consistent now it is stopped, read through a symlinked config dir (M-131), with its certificate (the
		# panel's pin stays) and an overrides file it had not consumed (B6)
		for cr_f in $MV_STORE; do
			[ ! -f "$cr_mv_store/$cr_f" ] || cp -p "$cr_mv_store/$cr_f" "$cr_state/$cr_f" || cr_fail "cannot copy the stock $cr_f"
		done
		# how many clients it has: the new server must have as many (read by the core that will serve them)
		cr_had=$(inst_store_read "$cr_mv_store" "$RUN_DIR/core" | awk -F'|' '$1 == "CSQTT_RB" && $2 == "clients" {print $3}')
		[ -n "$cr_had" ] || cr_fail "the clients of $cr_mv_store cannot be read" "check again"
		sync
		fr_stop_containers move_ || cr_fail "the stock container $cr_mv_ctr would not stop" "stop it, then try again"
		# the switch: one rename moves the box from theirs to ours
		: >"$cr_state/moved.new" && mv -f "$cr_state/moved.new" "$cr_state/moved" && sync || cr_fail "cannot switch"
	elif [ $cr_docker = 0 ]; then
		# enabled, then started on its own: systemd 255's `enable --now` exits 0 for a start that failed (the zoo, Ubuntu 24.04)
		run_cmd systemctl enable "$cr_unit" || cr_fail "$cr_unit could not be enabled"
	fi
	if [ $cr_docker = 1 ]; then
		mf_add container "$cr_ctr"
		# shellcheck disable=SC2086 # the flags are words of ours
		run_cmd dk_run "$cr_ctr" "$cr_image" "$cr_state" "$cr_fw" $cr_flags || cr_fail "Docker would not run $cr_ctr: $(dk_lines "$cr_ctr")"
	else
		run_cmd systemctl start "$cr_unit" || cr_fail "$cr_unit did not start: $(inst_start_lines "$cr_unit")"
	fi

	# verify: it runs, it alone holds its ports (SO_REUSEADDR makes a bind prove nothing), its TUN is up, the panel answers
	run_phase verify 80
	if [ $cr_move = 1 ]; then cr_secret=$(mv_secret); else cr_secret=$(sed -n 's/^secret_path=//p' "$RUN_DIR/secrets"); fi
	if [ $cr_docker = 1 ]; then
		cr_why=$(inst_verify "docker:$cr_ctr" "$cr_udp" "$cr_web" "$cr_iface" "$cr_secret")
		[ -z "$cr_why" ] || cr_why="$cr_why: $(dk_lines "$cr_ctr")"
	else
		cr_why=$(inst_verify "$cr_unit" "$cr_udp" "$cr_web" "$cr_iface" "$cr_secret")
	fi
	# (its server writes the count beside its store as it starts)
	if [ -z "$cr_why" ] && [ $cr_move = 1 ]; then
		cr_has=$(head -n 1 "$cr_state/clients.count" 2>/dev/null | tr -cd '0-9')
		[ "${cr_has:-0}" -ge "$cr_had" ] || cr_why="the new server has ${cr_has:-0} of $cr_had clients"
	fi
	[ -z "$cr_why" ] || cr_fail "$cr_why"
	aside_done
	# a move ends in the plan's order: its unit without the condition, the stock install's objects, the marker last
	[ $cr_move = 0 ] || mv_finish
	# (the server itself is on the disk before the result is said)
	[ ! -e "$cr_state/restore-in" ] || { sync; RUN_COPY=$cr_state; }
	[ -z "${cr_notes:-}" ] || printf '%s\n' "$cr_notes" >>"$RUN_LOG"
	# (the server runs with the owner's certificate already: a timer that would not start is said, never the server undone)
	if [ -f "$cr_state/cert_from" ] && ! cert_on; then cj_note="Продления не подхватятся сами: таймер не запустился"; fi
	run_phase "done" 100
	cj_note=${cj_note:+own certificate: $cj_note}
	run_result ok "$cj_note" "read the connection back"
}

# ── update: an instance of ours to another build, or the same one again («Починить») (P2-PLAN §3 B10) ─────────────────
# The new release in a directory of its own; at the switch the server is stopped, its store copied aside, `current` flipped
# in one rename and the server started; a failure from there puts the store copy and the old release back. Nothing of the
# instance's config is written: ports, env, its certificate, the secret path all stay (M-133, M-148).
UP_STORE='csqtt.db csqtt.db-wal csqtt.db-shm passwords.json passwords.json.imported'

# The store copied aside whole before the new build can touch it: built beside, synced (a reboot after the flip finds it on
# disk), then put in place of the last copy, so a copy that fails or is cut off leaves the store and that copy as they were
# (B10 review F1)
up_copy_store() {
	rm -rf "$up_copy.new" && mkdir -m 700 "$up_copy.new" || return 1
	for up_f in $UP_STORE; do
		[ ! -f "$up_state/$up_f" ] || cp -p "$up_state/$up_f" "$up_copy.new/$up_f" || return 1
	done
	sync
	rm -rf "$up_copy" && mv "$up_copy.new" "$up_copy"
}

# The store put back from that copy: every file copied beside its place first, then renamed into it, so neither a full disk nor
# a cut leaves a file missing; a file the copy has not (a WAL the new build made) goes
up_store_back() {
	rm -rf "$up_state/.restore" && mkdir -m 700 "$up_state/.restore" || return 1
	for up_f in $UP_STORE; do
		[ ! -f "$up_copy/$up_f" ] || cp -p "$up_copy/$up_f" "$up_state/.restore/$up_f" || return 1
	done
	for up_f in $UP_STORE; do
		if [ -f "$up_state/.restore/$up_f" ]; then mv -f "$up_state/.restore/$up_f" "$up_state/$up_f" || return 1
		else rm -f "$up_state/$up_f" || return 1; fi
	done
	rmdir "$up_state/.restore"
}

# up_current: the release `current` names, spelled as up_target is (card p3-server-envpass): a link made by hand may be relative
# (to current's folder) or name the same release another way, and a same build read as another one ran «Починить» as an
# update, whose failure or cancel then took away the release the server runs from (up_back, action_cleanup)
up_current() {
	uc_to=$(readlink "$up_root/current")
	case $uc_to in /* | '') ;; *) uc_to=$up_root/$uc_to ;; esac
	if [ -d "$up_target" ] && [ "$up_target" -ef "$uc_to" ]; then uc_to=$up_target; fi
	printf '%s\n' "$uc_to"
}

up_prune() {  # the release before stays for one more update; older ones go (an instance in Docker: their images with them)
	for up_r in "$up_root"/releases/*/; do
		up_r=${up_r%/}
		[ "$up_r" = "$up_new" ] || [ "$up_r" = "$up_old" ] || {
			rm -rf "$up_r"
			[ $up_docker = 0 ] || dk_image_rm "sanity-csqtt:${up_r##*/}"
		}
	done
	[ $up_docker = 0 ] || dk_rootfs_sweep
}

# The instance's server stopped and started on the build `current` names (P2 B13c): its unit, or, in Docker, its container made
# again from that build's image (the docker file's image line set from `current` first, so a removal or a read reads it); a
# container's openings and backend as its create's
up_stop() {
	if [ $up_docker = 1 ]; then docker stop -t 15 "$up_ctr" >/dev/null 2>&1; else systemctl stop "$up_unit" 2>/dev/null; fi
	return 0
}
up_start() {
	if [ $up_docker = 0 ]; then
		run_cmd systemctl start "$up_unit"
		return
	fi
	us_img=sanity-csqtt:$(basename "$(readlink "$up_root/current")")
	sed "s|^# image .*|# image $us_img|" "$up_state/docker" >"$up_state/docker.new" && mv -f "$up_state/docker.new" "$up_state/docker" || return 1
	docker rm -f "$up_ctr" >/dev/null 2>&1
	us_fw=none
	[ ! -f "$up_state/open.sh" ] || us_fw=iptables
	# shellcheck disable=SC2086 # the instance's own flags
	run_cmd dk_run "$up_ctr" "$us_img" "$up_state" "$us_fw" $up_flags
}
up_running() {
	# (in Docker the build that runs is its container's image, which must be the one `current` names: B13c review F6)
	if [ $up_docker = 1 ]; then
		[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' "$up_ctr" 2>/dev/null)" = "true sanity-csqtt:$(basename "$(readlink "$up_root/current")")" ]
	else systemctl is-active --quiet "$up_unit"; fi
}
up_where_runs() {  # for a result's cause: the server's state word
	if [ $up_docker = 1 ]; then docker inspect -f '{{.State.Status}}' "$up_ctr" 2>/dev/null || echo gone; else systemctl is-active "$up_unit"; fi
}

# up_back <why> [store]: back to the build before, setting up_why (empty: it serves). With `store` (the new build has run on it)
# the store comes back from the copy first; without, the new build never ran and the store stays as it is, and no copy is
# named (this run made none: one there is an older update's). `current` is flipped back only where it moved. The record goes
# once the box is back on disk; a store that cannot be put back keeps it, the unit stopped, so the next run tries again. Never
# run inside $(…): its results end the run
up_back() {
	up_stop
	if [ "${2:-}" = store ]; then
		up_where="the store before the update is whole in $up_copy"
		up_store_back 2>"$RUN_DIR/restore.err" ||
			run_result failed-not-rolled-back "$1; the store could not be put back: $(head -c 200 "$RUN_DIR/restore.err" | tr '\n' ' ')" \
				"free some disk, then «Запустить» or «Починить»: $up_where"
	elif [ "$up_new" = "$up_old" ]; then
		up_where="its store is its own: the same build runs on it"
	else
		up_where="its store is as it was: the new build never ran on it"
	fi
	if [ "$(readlink "$up_root/current")" != "$up_old" ]; then
		ln -sfn "$up_old" "$up_root/current.new" && mv -Tf "$up_root/current.new" "$up_root/current" ||
			run_result failed-not-rolled-back "$1; cannot switch back to $up_old" "«Починить»: $up_where"
	fi
	# the server back on the build before first, its record dropped only then (a cut between them must find the record:
	# B13c review F6); the failed build's directory and image after it (Docker refuses an image a container, stopped or not,
	# still uses: the zoo, 13:48 UTC)
	up_start >/dev/null 2>&1
	rm -f "$UP_PENDING"
	if [ "$up_new" != "$up_old" ]; then
		rm -rf "$up_new"
		[ $up_docker = 0 ] || dk_image_rm "sanity-csqtt:${up_new##*/}"
	fi
	up_why=$(inst_verify "$up_check" "$up_udp" "$up_web" "$up_iface" "$up_secret")
	[ -z "$up_why" ] || run_result failed-not-rolled-back \
		"$1; the rollback did not serve either: $up_why ($(up_where_runs), current -> $(readlink "$up_root/current"))" \
		"read its journal; $up_where"
}

up_rollback() {  # up_rollback <why> [store]: up_back, and the run ends there
	run_phase "roll back" 90
	up_back "$1" "${2:-}"
	run_result failed-rolled-back "$1" "the build it ran before runs again, its store as it was"
}

# An update left unfinished inside its switch (a reboot, a kill, a store that could not be put back) is settled first, from its
# record (B10 review F2):
#  - left before its flip (current still the build before), or the same build again: the build before runs on its own store,
#    which it may have served on since, so the store stays; what that update made goes; its unit is started if it is not running
#  - left after its flip: the new build is verified where it is; serving, the update is finished; not, it is rolled back with
#    the store from the copy (whole: the flip follows the synced copy). up_settled names the build that then serves, up_failed
#    the one rolled back from
up_recover() {
	rc_old=$(sed -n 's/^old=//p' "$UP_PENDING" | head -n 1) rc_new=$(sed -n 's/^new=//p' "$UP_PENDING" | head -n 1)
	# both are releases of this instance, or the record is not one this file wrote: it names nothing to remove then
	for rc_p in "$rc_old" "$rc_new"; do
		case ${rc_p#"$up_root/releases/"} in "$rc_p" | '' | */* | .*) rm -f "$UP_PENDING"; return 0 ;; esac
	done
	run_phase recover 8
	: >"$RUN_DIR/switching"
	rm -rf "$up_copy.new" "$up_state/.restore"
	if [ "$(readlink "$up_root/current")" != "$rc_new" ] || [ "$rc_new" = "$rc_old" ]; then
		up_running || up_start
		rm -f "$UP_PENDING"
		if [ "$rc_new" != "$rc_old" ] && [ "$rc_new" != "$(readlink "$up_root/current")" ]; then
			rm -rf "$rc_new"
			[ $up_docker = 0 ] || dk_image_rm "sanity-csqtt:${rc_new##*/}"
		fi
		return 0
	fi
	# (a record a build that served since has gone: a unit's ExecStartPost drops it after READY=1, our entrypoint in Docker once
	# its server holds its port after a boot, B13c review F2 and verify N1; Docker counts a restart loop as running)
	up_old=$rc_old up_new=$rc_new
	up_running || up_start
	up_why=$(inst_verify "$up_check" "$up_udp" "$up_web" "$up_iface" "$up_secret")
	if [ -n "$up_why" ]; then
		rc_cause="the update to ${rc_new##*/} left unfinished before does not serve: $up_why"
		up_back "$rc_cause" store
		up_settled=$rc_old up_failed=$rc_new
		return 0
	fi
	up_prune
	rm -f "$UP_PENDING"
	up_settled=$rc_new
}

action_update() {
	up_id=$(plan id) up_version=$(plan version) up_sha=$(plan core_sha)
	inst_id_ok "$up_id" || run_result failed-cleaned "bad instance id $up_id" "update the app"
	up_root=/opt/sanityprotocol/csqtt/$up_id up_state=/var/lib/sanityprotocol/csqtt/$up_id up_unit=sanity-csqtt-$up_id.service
	up_target=$up_root/releases/$up_version-$(printf '%.8s' "$up_sha") up_copy=$up_state/pre-update UP_PENDING=$up_state/update.pending
	# an instance in Docker (P2 B13c): its flags are its docker file's, its server its container on the image `current` names
	up_docker=0 up_ctr=sanity-csqtt-$up_id up_check=$up_unit
	if [ -f "$up_state/docker" ] && [ ! -f "$up_state/unit.saved" ]; then
		up_docker=1 up_check=docker:$up_ctr
		[ -L "$up_root/current" ] || run_result failed-cleaned "sqc-$up_id is not installed here" "check again"
		up_flags=$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "$up_state/docker" | head -n 1)
	else
		[ -f "/etc/systemd/system/$up_unit" ] && [ -L "$up_root/current" ] || run_result failed-cleaned "sqc-$up_id is not installed here" "check again"
		up_flags=$(sed -n "s|^ExecStart=$up_root/current/csqtt-server ||p" "/etc/systemd/system/$up_unit" | head -n 1)
	fi
	up_udp=$(printf '%s\n' "$up_flags" | sed -n 's/.*--listen [^ ]*:\([0-9]*\).*/\1/p')
	up_web=$(printf '%s\n' "$up_flags" | sed -n 's/.*--web-port \([0-9]*\).*/\1/p')
	up_iface=$(printf '%s\n' "$up_flags" | sed -n 's/.*--iface \([^ ]*\).*/\1/p')
	up_secret=$(inst_env "$up_state" CSQTT_WEB_SECRET_PATH)
	up_settled='' up_failed=''
	# while this run lives no start of the unit clears the record (its ExecStartPost looks for this marker): only a run knows
	# whether the build it went to serves. cmd_exec's trap takes it at the run's end; a run killed leaves it until the next one
	# or a boot (B10 verify of round 2, V1)
	UP_MARK=/run/sanity-csqtt-$up_id.updating
	: >"$UP_MARK"

	run_phase stage 10
	[ "$(sha256sum "$RUN_DIR/core" 2>/dev/null | cut -d' ' -f1)" = "$up_sha" ] || run_result failed-cleaned "the uploaded core is damaged" "try again"
	# shellcheck disable=SC2086 # the unit's own flags
	up_said=$("$RUN_DIR/core" $up_flags --version 2>&1 | head -n 1)
	[ "$up_said" = "csqtt $up_version CSQTT-WIRE-3" ] || run_result failed-cleaned "the new core does not run here with this instance's flags: $up_said" "check the box's architecture"
	[ ! -f "$UP_PENDING" ] || up_recover
	up_old=$(up_current) up_new=$up_target
	if [ -n "$up_settled" ]; then
		# what an update left unfinished was settled on this very build, and it serves: nothing is left to do
		[ "$up_settled" != "$up_new" ] || run_result ok "" "read the connection back"
		# it was rolled back from this very build just now: going to it again would fail as it did
		[ "$up_failed" != "$up_new" ] || run_result failed-rolled-back "$rc_cause" "the build it ran before runs again, its store as it was"
	fi
	# (in Docker: the images this run made go too, through the manifest's own kinds)
	MF_OBJECTS=''
	action_cleanup() {
		[ ! -d "$up_new" ] || [ "$up_new" = "$up_old" ] || rm -rf "$up_new"
		mf_undo
	}
	cr_fail() { action_cleanup; run_result failed-cleaned "$1" "${2:-check again}"; }
	if [ $up_docker = 1 ]; then
		# Docker answering, the root filesystem's image, the new build's image from it, and its core asked to run inside it
		docker info >/dev/null 2>&1 || cr_fail "Docker does not answer" "check Docker on the box"
		dk_rootfs "$(plan rootfs_sha256)" "$(plan rootfs_url)"
		up_img=sanity-csqtt:${up_new##*/}
		dk_image "sanity-csqtt-rootfs:$(printf '%.8s' "$(plan rootfs_sha256)")" "$up_img" "$RUN_DIR/core"
		# shellcheck disable=SC2086 # the instance's own flags
		up_said=$(docker run --rm --network none "$up_img" /opt/sanityprotocol/csqtt-server $up_flags --version 2>&1 | head -n 1)
		[ "$up_said" = "csqtt $up_version CSQTT-WIRE-3" ] || cr_fail "the new core does not run in its image: $up_said" "check the box's architecture"
	fi
	if [ "$up_new" != "$up_old" ]; then
		mkdir -p "$up_new" && install -m 755 "$RUN_DIR/core" "$up_new/csqtt-server.new" && mv -f "$up_new/csqtt-server.new" "$up_new/csqtt-server" ||
			{ action_cleanup; run_result failed-cleaned "cannot install the new release in $up_new" "check the box's disk"; }
	fi
	run_safe_point

	# switch (D4: a cancel is refused from here)
	run_phase switch 60
	: >"$RUN_DIR/switching"
	# (the main password its store keeps, an env's no longer set over it at the start: card p3-server-envpass)
	inst_env_main_out "$up_state" "$RUN_DIR/core" >/dev/null
	if [ "$up_new" = "$up_old" ]; then
		# «Починить»: the same build again, over a damaged or missing binary. Nothing migrates, so its store needs no copy, and
		# the copy from before the last real update is never overwritten by a build that may be the failing one (V1)
		up_with=''
		up_stop
		install -m 755 "$RUN_DIR/core" "$up_new/csqtt-server.new" && mv -f "$up_new/csqtt-server.new" "$up_new/csqtt-server" || up_rollback "cannot reinstall the binary"
	else
		# recorded, stopped, its store copied aside, `current` flipped (the record names its boot: in Docker the entrypoint drops
		# only an earlier boot's, never this run's own: B13c verify N1)
		up_with=store
		printf 'old=%s\nnew=%s\nboot=%s\n' "$up_old" "$up_new" "$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)" >"$UP_PENDING.new" &&
			mv -f "$UP_PENDING.new" "$UP_PENDING" ||
			{ rm -f "$UP_PENDING.new"; action_cleanup; run_result failed-cleaned "cannot write $UP_PENDING" "check the box's disk"; }
		up_stop
		if ! up_copy_store 2>"$RUN_DIR/copy.err"; then
			rm -rf "$up_copy.new"
			up_rollback "cannot keep a copy of the store aside: $(head -c 200 "$RUN_DIR/copy.err" | tr '\n' ' ')"
		fi
		ln -sfn "$up_new" "$up_root/current.new" && mv -Tf "$up_root/current.new" "$up_root/current" || up_rollback "cannot switch to $up_new"
	fi
	if [ $up_docker = 1 ]; then
		up_start || up_rollback "$up_ctr did not start on the new build: $(dk_lines "$up_ctr")" "$up_with"
	else
		up_start || up_rollback "$up_unit did not start on the new build: $(inst_start_lines "$up_unit")" "$up_with"
	fi

	run_phase verify 80
	up_why=$(inst_verify "$up_check" "$up_udp" "$up_web" "$up_iface" "$up_secret")
	[ -z "$up_why" ] || up_rollback "the new build does not serve: $up_why" "$up_with"
	up_prune
	rm -f "$UP_PENDING"
	# (one an earlier choice switched off serves again: it starts with the box too, as after «Запустить»)
	[ $up_docker = 1 ] || systemctl is-enabled --quiet "$up_unit" 2>/dev/null || run_cmd systemctl enable "$up_unit"
	# (the hourly look at the owner's certificate files, as this version has it)
	[ ! -f "$up_state/cert_from" ] || cert_on
	run_phase "done" 100
	run_result ok "" "read the connection back"
}

# ── remove, restore, restart: an instance of ours (P2-PLAN §3 B11; APP-PLAN §6.10) ────────────────────────────────────
# Bounded by construction: what goes is named by the id alone (its two roots, its unit, its SQC-<ID>_ objects, its
# openings in the manifest's host list, our drop-in when no instance of ours remains), never by a manifest's paths.
inst_paths() {  # inst_paths <id>: sets in_root in_state in_unit
	inst_id_ok "$1" || run_result failed-cleaned "bad instance id $1" "update the app"
	in_root=/opt/sanityprotocol/csqtt/$1 in_state=/var/lib/sanityprotocol/csqtt/$1 in_unit=sanity-csqtt-$1.service
}

# Our drop-in goes with the last instance of ours, unless a csqtt server still runs beside (a stock one, the side tool's, swg's):
# that one leans on the same floors, so the drop-in stays and keeps them across a boot, and a later create or restore finds
# them recorded there; a later removal when none runs takes it (B11a verify N1). A floor goes back to what its comment says it
# was only while its live value is still the one the drop-in set: one raised since by someone else keeps its value.
# ip_forward is never written back: Docker, a WireGuard, any router may have come to rely on it, and writing it resets every
# device's forwarding and accept_redirects (B11a review F1); it is the server's own tuning as well. The iptables-nft tables
# the server's rules made stay, empty and inert, until the next boot: telling them from an admin's (a DROP policy and nothing
# else) is not safe (B11a review F2)
host_dropin_drop() {
	# (a stock unit counts installed, running or not: slim and the side tool write no sysctl file of their own and refuse to
	# start with forwarding off, B18; its removal drops this file after it, B11c review F3)
	for hd_u in /etc/systemd/system/sanity-csqtt-*.service /etc/systemd/system/csqtt.service /etc/systemd/system/csqtt25.service; do
		# (our certificate's renewal unit is no instance: le_drop takes it after this, with the last instance, so counting it
		# kept the drop-in on every box with our certificate, the P2 public check's purge)
		case $hd_u in */sanity-csqtt-le.service) continue ;; esac
		[ -f "$hd_u" ] && return 0
	done
	# (an instance of ours in Docker counts by its docker file, whatever Docker's state: asking a stopped Docker would start it
	# through its socket, P2 B13a review F4; a removal takes the file, keeping its lines in unit.saved)
	for hd_d in /var/lib/sanityprotocol/csqtt/*/docker; do [ -f "$hd_d" ] && return 0; done
	[ -f "$HOST_DROPIN" ] || return 0
	! pgrep -x 'csqtt(25|-server|-swg)?' >/dev/null 2>&1 || return 0
	sed -n 's/^# \([a-z0-9_.]*\) was \(.*\)$/\1 \2/p' "$HOST_DROPIN" | while read -r hd_k hd_was; do
		[ "$hd_k" != net.ipv4.ip_forward ] || continue
		hd_set=$(sed -n "s/^$hd_k = //p" "$HOST_DROPIN" | head -n 1)
		[ "$(sysctl -n "$hd_k" 2>/dev/null | tr -s '\t ' '  ')" = "$hd_set" ] || continue
		sysctl -q -w "$hd_k=$hd_was" 2>/dev/null
	done
	rm -f "$HOST_DROPIN"
}

# inst_found_host <id> (after inst_paths): the host changes of an instance of ours found by their own names, for one whose
# manifest was lost (§1.3; B11c): ufw's rules commented sqc-<id>, firewalld's zone sqc<id> and policy sqc<id>-fwd (and its
# reload), the INPUT openings of its open.sh as its create recorded them. A port it opened in firewalld's default zone cannot
# be told from one that was open before, so it is not found: a removal leaves it open, never closes another's
inst_found_host() {
	if command -v ufw >/dev/null 2>&1; then
		ufw status 2>/dev/null | awk -v c="# sqc-$1" '$2 != "(v6)" && $0 ~ (c "[[:space:]]*$") {print "ufw rule=" $1}' | sort -u
	fi
	if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd -q --state 2>/dev/null; then
		if_fw=0
		if firewall-cmd --permanent --get-zones 2>/dev/null | tr ' ' '\n' | grep -qx "sqc$1"; then
			echo "firewalld-zone zone=sqc$1"
			if_fw=1
		fi
		if firewall-cmd --permanent --get-policies 2>/dev/null | tr ' ' '\n' | grep -qx "sqc$1-fwd"; then
			echo "firewalld-policy policy=sqc$1-fwd"
			if_fw=1
		fi
		[ $if_fw = 0 ] || echo firewalld-reload
	fi
	if [ -f "$in_state/open.sh" ]; then
		# the ports create opened: the UDP one, and the panel's unless it listens on 127.0.0.1 alone (B11c review F5)
		if_flags=$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "/etc/systemd/system/$in_unit" 2>/dev/null | head -n 1)
		if_ports="$(printf '%s\n' "$if_flags" | sed -n 's/.*--listen [^ ]*:\([0-9]*\).*/\1/p')/udp"
		printf '%s\n' "$if_flags" | grep -qE -- '--web-bind 127\.0\.0\.1( |$)' ||
			if_ports="$if_ports,$(printf '%s\n' "$if_flags" | sed -n 's/.*--web-port \([0-9]*\).*/\1/p')/tcp"
		echo "iptables-input ports=$if_ports"
	fi
	return 0
}

# inst_ours_only <id> (after inst_paths; stdin: the host changes a manifest names): those that are this instance's own by their
# names. A manifest is trusted for what its create recorded, never for another's: a corrupt one naming an admin's ufw rule, or
# another instance's, must not take it (P2-PLAN §2.4 «a corrupt manifest», the zoo's corrupt cell). ufw's rules commented
# sqc-<id>, as ufw keeps them whether it is on or off; firewalld's zone sqc<id>, its policy sqc<id>-fwd, a port in that zone or
# one of the instance's own ports in another, and the reload; a raised floor or the server's tuning by its key (run.sh's own
# lists), Docker's unit as a create enabled or started it. (A removal takes the last two out before: they stay with the box.
# A cut-off run's undo, «Продолжить» and a move's settle, keeps them: the operator's word of 2026-11-24, the guard)
inst_ours_only() {
	io_keys=" $(printf '%s\n%s\n' "$HOST_FLOORS" "$HOST_TUNING" | awk '{print $1}' | tr '\n' ' ') "
	io_ufw=''
	! command -v ufw >/dev/null 2>&1 || io_ufw=$(ufw show added 2>/dev/null)
	# its own ports, from its flags: its unit's, its container's, or those kept for «Восстановить»
	io_ports=''
	for io_f in "/etc/systemd/system/$in_unit" "$in_state/docker" "$in_state/unit.saved"; do
		[ -f "$io_f" ] || continue
		io_flags=$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "$io_f" | head -n 1)
		io_ports="$(printf '%s\n' "$io_flags" | sed -n 's/.*--listen [^ ]*:\([0-9][0-9]*\).*/\1/p')/udp"
		io_ports="$io_ports $(printf '%s\n' "$io_flags" | sed -n 's/.*--web-port \([0-9][0-9]*\).*/\1/p')/tcp"
		break
	done
	# (and the ports the caller's plan opened: a cut-off run's undo knows them from its own plan, wherever the box's flags went;
	# p2-cut-undo-guard review F1)
	io_ports="$io_ports ${in_ports:-}"
	while read -r io_kind io_rest; do
		[ -n "$io_kind" ] || continue
		io_zone='' io_port='' io_rule='' io_policy='' io_key='' io_unit=''
		for io_kv in $io_rest; do
			case $io_kv in
			zone=*) io_zone=${io_kv#zone=} ;; port=*) io_port=${io_kv#port=} ;; rule=*) io_rule=${io_kv#rule=} ;;
			policy=*) io_policy=${io_kv#policy=} ;; key=*) io_key=${io_kv#key=} ;; unit=*) io_unit=${io_kv#unit=} ;;
			esac
		done
		case $io_kind in
		ufw) printf '%s\n' "$io_ufw" | grep -qxF "ufw allow $io_rule comment 'sqc-$1'" || continue ;;
		firewalld-zone) [ "$io_zone" = "sqc$1" ] || continue ;;
		firewalld-policy) [ "$io_policy" = "sqc$1-fwd" ] || continue ;;
		firewalld-port)
			io_own=0
			case " $io_ports " in *" $io_port "*) [ -z "$io_port" ] || io_own=1 ;; esac
			[ "$io_zone" = "sqc$1" ] || [ $io_own = 1 ] || continue
			;;
		firewalld-reload) ;;
		sysctl)
			io_own=0
			case $io_keys in *" $io_key "*) [ -z "$io_key" ] || io_own=1 ;; esac
			[ $io_own = 1 ] || continue
			;;
		service-enabled | service-started) [ "$io_unit" = docker.service ] || continue ;;
		*) continue ;;
		esac
		printf '%s\n' "$io_kind${io_rest:+ $io_rest}"
	done
	return 0
}

# inst_ctr_gone <container> [image] (after inst_paths): an instance's container stopped gracefully (its server takes its own
# rules), then gone; our images once no container uses them (Docker refuses while one does: its own count), the instance's
# before the root filesystem's: every release's, the one before an update is kept with its release (B13c review F1); a restore
# taking a cut restore down keeps them, the same again
inst_ctr_gone() {
	if [ -n "$1" ] && docker container inspect "$1" >/dev/null 2>&1; then
		run_cmd docker stop -t 15 "$1"
		run_cmd docker rm -f "$1"
	fi
	[ "${IN_KEEP_IMAGES:-0}" = 0 ] || return 0
	dk_image_rm "${2:-}"
	for in_r in "$in_root"/releases/*/; do [ ! -d "$in_r" ] || dk_image_rm "sanity-csqtt:$(basename "$in_r")"; done
	dk_rootfs_sweep
}

# inst_hand_over <id>: an opening of MF_HOST whose port another instance of ours has too is that one's from here on, not closed
# with this one (card p3-move-twice): a create passes over a port it finds open, so the other may have no opening of its own
inst_hand_over() {
	for ho_d in /var/lib/sanityprotocol/csqtt/*/; do
		ho_d=${ho_d%/} ho_id=$(basename "$ho_d")
		[ "$ho_id" != "$1" ] && [ -f "$ho_d/manifest.json" ] && [ ! -f "$ho_d/unit.saved" ] || continue
		ho_flags=$(cat "/etc/systemd/system/sanity-csqtt-$ho_id.service" "$ho_d/docker" 2>/dev/null | sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' | head -n 1)
		ho_ports=" $(printf '%s\n' "$ho_flags" | sed -n 's/.*--listen [^ ]*:\([0-9][0-9]*\).*/\1/p')/udp "
		printf '%s\n' "$ho_flags" | grep -qE -- '--web-bind 127\.0\.0\.1( |$)' ||
			ho_ports="$ho_ports$(printf '%s\n' "$ho_flags" | sed -n 's/.*--web-port \([0-9][0-9]*\).*/\1/p')/tcp "
		ho_take='' ho_rest=''
		while read -r ho_kind ho_line; do
			ho_port=''
			case "$ho_kind $ho_line" in
			"ufw rule="*) ho_port=${ho_line#rule=} ;;
			"firewalld-port zone=sqc$1 "*) ;;
			"firewalld-port "*) ho_port=${ho_line##*port=} ;;
			esac
			case "$ho_ports" in *" ${ho_port:-none} "*) ho_take="$ho_take
$ho_kind $ho_line" ;; *) ho_rest="$ho_rest
$ho_kind $ho_line" ;; esac
		done <<EOF
$MF_HOST
EOF
		[ -n "$ho_take" ] || continue
		MF_HOST=$ho_rest
		# (ufw keeps one rule a port: the same rule again only renames it)
		printf '%s\n' "$ho_take" | sed -n 's/^ufw rule=//p' | while read -r ho_r; do run_cmd ufw allow "$ho_r" comment "sqc-$ho_id"; done
		# (its manifest keeps the run that made it)
		(
			RUN_ID=$(sed -n 's/.*"run":"\([^"]*\)".*/\1/p' "$ho_d/manifest.json")
			MF=$ho_d/manifest.json MF_ID=$ho_id MF_OBJECTS=$(mf_objects_of "$ho_d/manifest.json") MF_HOST="$(mf_host_of "$ho_d/manifest.json")$ho_take"
			mf_write
		)
	done
	return 0
}

# inst_take_down <id> (after inst_paths): an instance of ours stopped and taken off the box by its id alone: its unit, its
# tagged rules, its openings (ufw's and firewalld's through their tool; the iptables ones go with its unit's stop), the drop-in
# with the last instance, its release. The state dir stays as it is
inst_take_down() {
	MF=$in_state/manifest.json MF_ID=$1
	# (a manifest lost by hand: its openings found by their names, so a later «Восстановить» opens them again, B11c review F2)
	# (Docker enabled or started by its create stays so: other containers may rely on it by now, P2 B13a)
	if [ -f "$MF" ]; then MF_HOST=$(mf_host_of "$MF" 2>/dev/null | grep -v '^sysctl ' | grep -v '^service-' | inst_ours_only "$1")
	else MF_HOST=$(inst_found_host "$1"); fi
	inst_hand_over "$1"
	if [ -f "/etc/systemd/system/$in_unit" ]; then
		run_cmd systemctl disable --now "$in_unit"
		rm -f "/etc/systemd/system/$in_unit"
		systemctl daemon-reload
		systemctl reset-failed "$in_unit" >/dev/null 2>&1
	fi
	if [ -f "$in_state/docker" ]; then
		inst_ctr_gone "$(sed -n 's/^# docker //p' "$in_state/docker")" "$(sed -n 's/^# image //p' "$in_state/docker")"
		# (its lines are unit.saved's now, for «Восстановить»: the file alone marks a live instance, review F4)
		rm -f "$in_state/docker"
	fi
	inst_sweep "$1"
	host_undo
	host_dropin_drop
	rm -rf "$in_root"
	rm -f "$in_state/open.sh"
	# (its Let's Encrypt reference: with the last one, our timer, venv and ACME state, P2 B14)
	le_drop "$in_state"
}

action_remove() {
	rm_id=$(plan id) rm_purge=$(plan purge)
	inst_paths "$rm_id"
	[ -e "$in_state" ] || [ -e "$in_root" ] || [ -f "/etc/systemd/system/$in_unit" ] || run_result failed-cleaned "sqc-$rm_id is not here" "check again"
	# (a silent Docker shows no container: the removal would pass over it, say ok, and its server would come back with Docker)
	[ ! -f "$in_state/docker" ] || ! command -v docker >/dev/null 2>&1 || dk_answers ||
		run_result failed-cleaned "Docker does not answer" "start Docker, then remove again"
	# its flags kept for «Восстановить» when the store stays, with the release it ran (a phone with an older core must not
	# restore it: M-150, B11a review F6); nothing has changed if they cannot be
	# (a Docker instance's are its docker file's, its release its image's tag: P2 B13a)
	rm_def='' rm_rel=''
	if [ -f "/etc/systemd/system/$in_unit" ]; then
		rm_def=/etc/systemd/system/$in_unit rm_rel=$(basename "$(readlink "$in_root/current" 2>/dev/null)" 2>/dev/null)
	elif [ -f "$in_state/docker" ]; then
		rm_def=$in_state/docker rm_rel=$(sed -n 's/^# image sanity-csqtt://p' "$in_state/docker")
	fi
	if [ "$rm_purge" != 1 ] && [ -d "$in_state" ] && [ -n "$rm_def" ]; then
		{ printf '# release %s\n' "$rm_rel"; cat "$rm_def"; } >"$in_state/unit.saved.new" && mv -f "$in_state/unit.saved.new" "$in_state/unit.saved" ||
			{ rm -f "$in_state/unit.saved.new"; run_result failed-cleaned "cannot keep sqc-$rm_id's flags in $in_state" "check the box's disk"; }
	fi
	run_phase stop 20
	: >"$RUN_DIR/switching"
	inst_take_down "$rm_id"
	run_phase remove 50
	if [ "$rm_purge" = 1 ]; then
		rm -rf "$in_state"
		rmdir /var/lib/sanityprotocol/csqtt 2>/dev/null
	elif [ -d "$in_state" ]; then
		# what stays: the store, env, certificate, the unit's flags; the manifest names the state dir alone now
		MF_OBJECTS="dir $in_state" MF_HOST=''
		mf_write
	fi
	cert_gone
	rmdir /opt/sanityprotocol/csqtt /opt/sanityprotocol 2>/dev/null
	run_phase "done" 100
	if [ "$rm_purge" = 1 ]; then run_result ok "" "sqc-$rm_id is gone, its clients with it"; fi
	run_result ok "" "sqc-$rm_id is gone; its store stays: «Восстановить» brings its clients back"
}

# «Восстановить»: the kept store under the same id, its unit made again from the flags it ran with, the host prepared as a
# create prepares it; the store is never touched, so its clients and passwords come back
action_restore() {
	rs_id=$(plan id) rs_version=$(plan version) rs_sha=$(plan core_sha)
	inst_paths "$rs_id"
	[ -f "$in_state/unit.saved" ] || run_result failed-cleaned "sqc-$rs_id has no kept store to restore" "check again"
	# a store an instance in Docker kept (P2 B13c): it comes back in Docker, its container made again from today's image
	rs_docker=0 rs_ctr=sanity-csqtt-$rs_id rs_dk_live=0
	! grep -q '^# docker ' "$in_state/unit.saved" || rs_docker=1
	# (Docker is asked only while it runs: a stopped one's socket would start it, and with it every container that has a
	# restart policy, unrecorded and unannounced: B13c review F4; a systemd restore never asks it)
	[ $rs_docker = 0 ] || ! systemctl is-active --quiet docker.service || rs_dk_live=1
	if [ -e "$in_root" ] || [ -f "/etc/systemd/system/$in_unit" ] || { [ $rs_dk_live = 1 ] && docker container inspect "$rs_ctr" >/dev/null 2>&1; }; then
		systemctl is-active --quiet "$in_unit" && run_result failed-cleaned "sqc-$rs_id is installed already" "check again"
		[ $rs_dk_live = 0 ] || [ "$(docker inspect -f '{{.State.Running}}' "$rs_ctr" 2>/dev/null)" != true ] ||
			run_result failed-cleaned "sqc-$rs_id is installed already" "check again"
		# a restore (or a removal) cut off before its end left part of it, its flags still kept: what it made goes first, by
		# the id, as a removal takes it, and the restore runs again (B11a review F4)
		run_phase "take down" 5
		: >"$RUN_DIR/switching"
		# (the images a cut restore made stay for this one: the same again, B13c review)
		IN_KEEP_IMAGES=1
		inst_take_down "$rs_id"
		IN_KEEP_IMAGES=0
		MF_OBJECTS="dir $in_state" MF_HOST=''
		mf_write
		rm -f "$RUN_DIR/switching"
	fi
	rs_flags=$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "$in_state/unit.saved" | head -n 1)
	rs_udp=$(printf '%s\n' "$rs_flags" | sed -n 's/.*--listen [^ ]*:\([0-9]*\).*/\1/p')
	rs_web=$(printf '%s\n' "$rs_flags" | sed -n 's/.*--web-port \([0-9]*\).*/\1/p')
	rs_iface=$(printf '%s\n' "$rs_flags" | sed -n 's/.*--iface \([^ ]*\).*/\1/p')
	rs_slot=$(printf '%s\n' "$rs_flags" | sed -n 's/.*--instance-slot \([0-9]*\).*/\1/p')
	rs_bind=$(printf '%s\n' "$rs_flags" | sed -n 's/.*--web-bind \([^ ]*\).*/\1/p')
	rs_secret=$(inst_env "$in_state" CSQTT_WEB_SECRET_PATH)
	# its own ports, interface and slot must be free again: its clients come back on them
	aside_check
	for rs_p in $rs_udp $rs_web; do
		rs_line=$(ss -H -ltunp "( sport = :$rs_p )" 2>/dev/null | head -n 1)
		[ -z "$rs_line" ] || aside_holds "$(printf '%s\n' "$rs_line" | sed -n 's/.*users:(("\([^"]*\)".*/\1/p')" ||
			run_result failed-cleaned "port $rs_p is held now" "free it, or remove the kept store"
	done
	! ip link show "$rs_iface" >/dev/null 2>&1 || run_result failed-cleaned "interface $rs_iface exists now" "check again"
	for rs_u in /etc/systemd/system/sanity-csqtt-*.service /var/lib/sanityprotocol/csqtt/*/docker; do
		# (an instance of ours in Docker, or a kept store of one, by its docker file: P2 B13a)
		[ "$rs_u" != "$in_state/docker" ] || continue
		if [ -f "$rs_u" ] && sed -n 's/^ExecStart=//p' "$rs_u" | grep -qE -- "--instance-slot $rs_slot( |\$)"; then
			rs_who=${rs_u##*/}
			[ "$rs_who" != docker ] || rs_who=sanity-csqtt-$(basename "${rs_u%/docker}")
			run_result failed-cleaned "slot $rs_slot is $rs_who's now" "remove the kept store, or that instance"
		fi
	done
	cr_id=$rs_id cr_state=$in_state cr_unit=$in_unit cr_iface=$rs_iface
	cr_open="$rs_udp/udp"
	[ "$rs_bind" = 127.0.0.1 ] || cr_open="$cr_open $rs_web/tcp"
	MF=$in_state/manifest.json MF_ID=$rs_id MF_OBJECTS='' MF_HOST=''
	# what this run makes (never the state dir: it holds the clients) goes if it fails, and the manifest names the kept store
	# alone again, as the removal left it (B11a review F5)
	action_cleanup() {
		mf_undo
		[ ! -e "$RUN_DIR/switching" ] || cr_server_undo
		host_undo
		rmdir /opt/sanityprotocol/csqtt /opt/sanityprotocol 2>/dev/null
		MF_OBJECTS="dir $in_state" MF_HOST=''
		mf_write
		return 0
	}
	cr_fail() { action_cleanup; run_result failed-cleaned "$1" "${2:-check again}"; }

	run_phase stage 10
	[ "$(sha256sum "$RUN_DIR/core" 2>/dev/null | cut -d' ' -f1)" = "$rs_sha" ] || cr_fail "the uploaded core is damaged" "try again"
	# shellcheck disable=SC2086 # the flags it ran with
	rs_said=$("$RUN_DIR/core" $rs_flags --version 2>&1 | head -n 1)
	[ "$rs_said" = "csqtt $rs_version CSQTT-WIRE-3" ] || cr_fail "the core does not run here with this instance's flags: $rs_said" "check the box's architecture"
	host_iptables
	cr_fw=$(host_fw_mode)
	run_safe_point
	rs_release=$in_root/releases/$rs_version-$(printf '%.8s' "$rs_sha")
	mf_add dir "$in_root"
	mkdir -p "$rs_release" && chmod 755 /opt/sanityprotocol /opt/sanityprotocol/csqtt "$in_root" "$in_root/releases" "$rs_release" &&
		install -m 755 "$RUN_DIR/core" "$rs_release/csqtt-server" && ln -sfn "$rs_release" "$in_root/current" || cr_fail "cannot install the core"
	rs_open_unit=''
	[ "$cr_fw" != iptables ] || rs_open_unit=$(inst_open_sh "$rs_id" "$in_state" "$cr_open") || cr_fail "cannot write $in_state/open.sh"
	if [ $rs_docker = 1 ]; then
		# Docker as a create makes it ready, the root filesystem's image and today's image from it, its core asked to run in it;
		# the docker file names them, its flags those it ran with
		command -v docker >/dev/null 2>&1 || cr_fail "Docker is not installed here" "install Docker, or remove the kept store"
		dk_daemon
		rs_rootfs=sanity-csqtt-rootfs:$(printf '%.8s' "$(plan rootfs_sha256)")
		rs_image=sanity-csqtt:$rs_version-$(printf '%.8s' "$rs_sha")
		dk_rootfs "$(plan rootfs_sha256)" "$(plan rootfs_url)"
		dk_image "$rs_rootfs" "$rs_image" "$RUN_DIR/core"
		# shellcheck disable=SC2086 # the flags it ran with
		rs_said=$(docker run --rm --network none "$rs_image" /opt/sanityprotocol/csqtt-server $rs_flags --version 2>&1 | head -n 1)
		[ "$rs_said" = "csqtt $rs_version CSQTT-WIRE-3" ] || cr_fail "the core does not run in its image: $rs_said" "check the box's architecture"
		# (its own object: a failed or cancelled restore takes it, never leaving it beside unit.saved: B13c review F5)
		mf_add file "$in_state/docker"
		printf '# docker %s\n# image %s\n# rootfs %s\nExecStart=/opt/sanityprotocol/csqtt-server %s\n' "$rs_ctr" "$rs_image" "$rs_rootfs" \
			"$rs_flags" >"$in_state/docker" || cr_fail "cannot write $in_state/docker"
	else
		mf_add unit "/etc/systemd/system/$in_unit"
		inst_unit_text "$rs_id" "$in_root" "$in_state" "$rs_flags" "$rs_open_unit" >"/etc/systemd/system/$in_unit" || cr_fail "cannot write $in_unit"
		systemctl daemon-reload
	fi
	run_safe_point
	run_phase host 45
	# (in Docker the server's own tuning too, as its create's: P2 B13a review F5)
	if [ $rs_docker = 1 ]; then host_sysctl tuning; else host_sysctl; fi
	host_firewall
	[ "$cr_fw" != iptables ] || host_add iptables-input "ports=$(printf '%s' "$cr_open" | tr ' ' ,)"
	run_safe_point
	run_phase switch 60
	for cr_k in $CR_SERVER_SYSCTLS; do printf '%s=%s\n' "$cr_k" "$(sysctl -n "$cr_k" 2>/dev/null)"; done >"$RUN_DIR/sysctl-before"
	! command -v nft >/dev/null 2>&1 || nft list tables >"$RUN_DIR/nft-before" 2>/dev/null
	awk '{print $1}' /proc/modules >"$RUN_DIR/modules-before" 2>/dev/null
	: >"$RUN_DIR/switching"
	# (the main password its store keeps, an env's no longer set over it at the start: card p3-server-envpass)
	inst_env_main_out "$in_state" "$RUN_DIR/core" >/dev/null
	# (a unit's own start at boot first, the others' off after it: a power cut in between leaves one that serves)
	[ $rs_docker = 1 ] || run_cmd systemctl enable "$in_unit" || cr_fail "$in_unit could not be enabled"
	aside_take || cr_fail "another server on this port would not stop" "stop it, then try again"
	if [ $rs_docker = 1 ]; then
		mf_add container "$rs_ctr"
		# shellcheck disable=SC2086 # the flags it ran with
		run_cmd dk_run "$rs_ctr" "$rs_image" "$in_state" "$cr_fw" $rs_flags || cr_fail "Docker would not run $rs_ctr: $(dk_lines "$rs_ctr")"
		run_phase verify 80
		rs_why=$(inst_verify "docker:$rs_ctr" "$rs_udp" "$rs_web" "$rs_iface" "$rs_secret")
		[ -z "$rs_why" ] || rs_why="$rs_why: $(dk_lines "$rs_ctr")"
	else
		# started on its own: systemd 255's `enable --now` exits 0 for a start that failed (the zoo, Ubuntu 24.04)
		run_cmd systemctl start "$in_unit" || cr_fail "$in_unit did not start: $(inst_start_lines "$in_unit")"
		run_phase verify 80
		rs_why=$(inst_verify "$in_unit" "$rs_udp" "$rs_web" "$rs_iface" "$rs_secret")
	fi
	[ -z "$rs_why" ] || cr_fail "$rs_why"
	aside_done
	# the manifest names the state dir again, first, as a create's does
	MF_OBJECTS="dir $in_state$(printf '\n%s' "$MF_OBJECTS")"
	mf_write
	rm -f "$in_state/unit.saved"
	# (the owner's certificate files, named before the removal: one that is gone or refused leaves the last pair and its cause)
	[ ! -f "$in_state/cert_from" ] || cert_on
	run_phase "done" 100
	run_result ok "" "read the connection back"
}

# ── the owner's own certificate (card p3-own-cert) ───────────────────────────────────────────────────────────────────────
# A server whose state dir has `cert_from` (two lines: the paths of the full chain and of its key) shows the owner's certificate.
# The server's binary checks and copies the pair (--take-cert), on the host for a service and a container alike; the timer asks it
# every hour, so a renewal by the owner's program arrives by itself. The unit is not named sanity-csqtt-*: every such service is
# read as a server, by the apps already out too.
CERT_SCRIPT=/opt/sanityprotocol/panel-cert.sh
CERT_UNIT=/etc/systemd/system/sanity-panel-cert

cert_script_text() {
	cat <<'EOF'
#!/bin/sh
# SanityProtocol csqtt (card p3-own-cert): the panels' certificates from the files their owner named, run by sanity-panel-cert.timer
SQC_DIR=${SQC_DIR:-/var/lib/sanityprotocol/csqtt}
SQC_ROOT=${SQC_ROOT:-/opt/sanityprotocol/csqtt}
CERT_UNIT=${CERT_UNIT:-/etc/systemd/system/sanity-panel-cert}
exec 9<"$0"
flock 9
used=0
for d in "$SQC_DIR"/*/; do
	d=${d%/}
	i=${d##*/}
	[ -f "$d/cert_from" ] && [ ! -f "$d/unit.saved" ] || continue
	used=1
	# (one writer of the pair: a Let's Encrypt lineage beside the owner's files is left from a run that was cut)
	rm -f "$d/le"
	case $("$SQC_ROOT/$i/current/csqtt-server" --take-cert "$d" 2>/dev/null) in 'CSQTT_CERT|taken'*) ;; *) continue ;; esac
	if [ -f "$d/docker" ]; then
		# (a stopped Docker is not started through its socket for this: its container reads the files when it starts)
		systemctl is-active --quiet docker.service || continue
		docker kill -s USR1 "sanity-csqtt-$i" >/dev/null 2>&1 || logger -t sanity-panel-cert "cannot signal sanity-csqtt-$i"
	else
		p=$(systemctl show -p MainPID --value "sanity-csqtt-$i.service" 2>/dev/null)
		[ "${p:-0}" -gt 0 ] 2>/dev/null || continue
		kill -USR1 "$p" || logger -t sanity-panel-cert "cannot signal sanity-csqtt-$i.service"
	fi
done
[ $used = 0 ] || exit 0
# nobody uses it any more, whoever removed the last such server: nothing of it stays
systemctl disable --now sanity-panel-cert.timer >/dev/null 2>&1
rm -f "$CERT_UNIT.timer" "$CERT_UNIT.service" "$0"
systemctl daemon-reload
rmdir "${0%/*}" 2>/dev/null
exit 0
EOF
}

# cert_on: the script and its timer in place, and one pass now
cert_on() {
	mkdir -p "${CERT_SCRIPT%/*}" && cert_script_text >"$CERT_SCRIPT.new" && chmod 755 "$CERT_SCRIPT.new" || return 1
	# (one that says the same stays: its lock is the file itself)
	if cmp -s "$CERT_SCRIPT.new" "$CERT_SCRIPT"; then rm -f "$CERT_SCRIPT.new"; else mv -f "$CERT_SCRIPT.new" "$CERT_SCRIPT" || return 1; fi
	printf '[Unit]\nDescription=SanityProtocol csqtt: the panel certificates their owner renews\n\n[Service]\nType=oneshot\nExecStart=%s\n' \
			"$CERT_SCRIPT" >"$CERT_UNIT.service" &&
		printf '[Unit]\nDescription=SanityProtocol csqtt: the panel certificates their owner renews, every hour\n\n[Timer]\nOnBootSec=30s\nOnCalendar=hourly\n\n[Install]\nWantedBy=timers.target\n' \
			>"$CERT_UNIT.timer" || return 1
	systemctl daemon-reload
	run_cmd systemctl enable --now sanity-panel-cert.timer || return 1
	"$CERT_SCRIPT"
}

# cert_gone: after a removal, the script's own look at whether anybody is left who needs it
cert_gone() { [ ! -x "$CERT_SCRIPT" ] || "$CERT_SCRIPT"; }

# cert_judge <binary> <chain> <key> <panel address>: whether the panel could use the pair. A refusal in cj_why, as «<field>: <words>»;
# the words of a good pair the owner should read in cj_note, its last day in cj_until, its names in cj_names
cert_judge() {
	cj_why='' cj_note='' cj_until='' cj_names=''
	cj_said=$("$1" --check-cert "$2" "$3" "$4" 2>/dev/null | grep '^CSQTT_CERT|' | head -n 1)
	cj_field() { printf '%s\n' "$cj_said" | cut -d'|' -f"$1" | sed 's/%0[AD]/ /g; s/%7C/|/g; s/%25/%/g'; }
	case $cj_said in
	'CSQTT_CERT|good|'*) cj_until=$(cj_field 3) cj_note=$(cj_field 4) cj_names=$(cj_field 5) ;;
	'CSQTT_CERT|refused|'*) cj_why="$(cj_field 3): $(cj_field 4)" ;;
	*) return 1 ;;
	esac
	return 0
}

# cert_from_put <state dir>: the plan's two paths as the choice
cert_from_put() {
	(umask 077 && printf '%s\n%s\n' "$(plan cert_from)" "$(plan cert_key)" >"$1/cert_from.new") && mv -f "$1/cert_from.new" "$1/cert_from"
}

# «Сертификат панели» of a server that runs: the plan's pair, for the plan's panel address; no paths: the owner's files no longer
# used, and the server's own certificate made anew
action_cert() {
	ct_id=$(plan id) ct_host=$(plan panel_host)
	inst_paths "$ct_id"
	ct_def=/etc/systemd/system/$in_unit ct_bin=$in_root/current/csqtt-server le_id=$ct_id
	[ -f "$ct_def" ] || ct_def=$in_state/docker
	[ -f "$ct_def" ] && [ -f "$in_state/env" ] && [ ! -f "$in_state/unit.saved" ] ||
		run_result failed-cleaned "sqc-$ct_id is not installed here" "check again"
	run_phase prepare 10
	if [ -z "$(plan cert_from)$(plan cert_key)" ]; then
		[ -f "$in_state/cert_from" ] || run_result ok "" "read the connection back"
		rm -f "$in_state/cert_from" "$in_state/cert_why"
		cert_gone
		"$ct_bin" --take-cert "$in_state" >/dev/null 2>&1 || run_result failed-not-rolled-back "the server's own certificate could not be made" "check the box's disk"
		le_signal
		run_phase "done" 100
		run_result ok "" "read the connection back"
	fi
	! grep -q -- '--web-bind 127\.0\.0\.1' "$ct_def" || run_result failed-cleaned "own certificate: the panel listens on 127.0.0.1 only" ""
	case $ct_host in '' | *[!A-Za-z0-9.:_-]*) run_result failed-cleaned "the plan's address is no address" "update the app" ;; esac
	cert_judge "$ct_bin" "$(plan cert_from)" "$(plan cert_key)" "$ct_host" ||
		run_result failed-cleaned "own certificate: this server's version cannot use the owner's files" "update the server"
	[ -z "$cj_why" ] || run_result failed-cleaned "own certificate, $cj_why" ""
	run_safe_point
	run_phase install 60
	# the address first: the pair is checked against it again when it is taken
	if [ "$(inst_env "$in_state" CSQTT_PANEL_HOST)" != "$ct_host" ]; then
		(umask 077 && { grep -v '^CSQTT_PANEL_HOST=' "$in_state/env"; printf 'CSQTT_PANEL_HOST=%s\n' "$ct_host"; } >"$in_state/env.new") &&
			mv -f "$in_state/env.new" "$in_state/env" || run_result failed-cleaned "cannot write $in_state/env" "check the box's disk"
	fi
	cert_from_put "$in_state" || run_result failed-not-rolled-back "cannot write $in_state/cert_from" "check the box's disk"
	[ ! -f "$in_state/le" ] || le_drop "$in_state"
	cert_on || run_result failed-not-rolled-back "the certificate's timer would not start" "try again"
	[ ! -s "$in_state/cert_why" ] || run_result failed-not-rolled-back "own certificate: $(cat "$in_state/cert_why")" "try again"
	run_phase verify 90
	# (against the owner's file, so a pair that never got into place is seen)
	tls_serves "$ct_def" "$(plan cert_from)" ||
		run_result failed-not-rolled-back "the server did not take the new certificate (it keeps the one it had)" "«Перезапустить», then read the connection back"
	run_phase "done" 100
	cj_note=${cj_note:+own certificate: $cj_note}
	run_result ok "$cj_note" "read the connection back"
}

# «Перезапустить» and «Запустить»: the unit (re)started and verified
action_restart() {
	rt_id=$(plan id)
	inst_paths "$rt_id"
	aside_check
	# (one chosen over the others on its port and not serving leaves the box as it was: run_result puts them back)
	rt_fail() {
		[ -s "$RUN_DIR/aside" ] && run_result failed-rolled-back "$1" "read its journal («Журнал»)"
		run_result failed-not-rolled-back "$1" "read its journal («Журнал»)"
	}
	if [ -f "$in_state/docker" ] && [ ! -f "$in_state/unit.saved" ]; then
		# a Docker instance's container (P2 B13a): restarted, or started when stopped
		rt_ctr=$(sed -n 's/^# docker //p' "$in_state/docker") rt_check=docker:$(sed -n 's/^# docker //p' "$in_state/docker")
		docker container inspect "$rt_ctr" >/dev/null 2>&1 || run_result failed-cleaned "sqc-$rt_id's container is gone" "check again"
		rt_flags=$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "$in_state/docker" | head -n 1)
		run_phase switch 50
		: >"$RUN_DIR/switching"
		# (the main password its store keeps, an env's no longer set over it at the start: card p3-server-envpass)
		inst_env_main_out "$in_state" "$in_root/current/csqtt-server" >/dev/null
		aside_keep container "$rt_ctr" || run_result failed-cleaned "cannot write $RUN_DIR/aside" "check the box's disk"
		aside_take || rt_fail "another server on this port would not stop"
		# on the build `current` names: a container of another image (an update cut between its flip and its container) is
		# made again, never restarted on the build before (B13c review F6)
		rt_img=sanity-csqtt:$(basename "$(readlink "$in_root/current")")
		if [ "$(docker inspect -f '{{.Config.Image}}' "$rt_ctr" 2>/dev/null)" != "$rt_img" ]; then
			sed "s|^# image .*|# image $rt_img|" "$in_state/docker" >"$in_state/docker.new" && mv -f "$in_state/docker.new" "$in_state/docker" ||
				run_result failed-cleaned "cannot write $in_state/docker" "check the box's disk"
			docker rm -f "$rt_ctr" >/dev/null 2>&1
			rt_fw=none
			[ ! -f "$in_state/open.sh" ] || rt_fw=iptables
			# shellcheck disable=SC2086 # the instance's own flags
			run_cmd dk_run "$rt_ctr" "$rt_img" "$in_state" "$rt_fw" $rt_flags ||
				rt_fail "$rt_ctr did not start: $(dk_lines "$rt_ctr")"
		else
			run_cmd docker restart -t 15 "$rt_ctr" ||
				rt_fail "$rt_ctr did not start: $(dk_lines "$rt_ctr")"
		fi
	else
		[ -f "/etc/systemd/system/$in_unit" ] || run_result failed-cleaned "sqc-$rt_id is not installed here" "check again"
		rt_check=$in_unit
		rt_flags=$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "/etc/systemd/system/$in_unit" | head -n 1)
		run_phase switch 50
		: >"$RUN_DIR/switching"
		inst_env_main_out "$in_state" "$in_root/current/csqtt-server" >/dev/null
		aside_keep unit "$in_unit" || run_result failed-cleaned "cannot write $RUN_DIR/aside" "check the box's disk"
		aside_take || rt_fail "another server on this port would not stop"
		run_cmd systemctl enable "$in_unit"
		run_cmd systemctl restart "$in_unit" || rt_fail "$in_unit did not start: $(inst_start_lines "$in_unit")"
	fi
	run_phase verify 80
	rt_why=$(inst_verify "$rt_check" "$(printf '%s\n' "$rt_flags" | sed -n 's/.*--listen [^ ]*:\([0-9]*\).*/\1/p')" \
		"$(printf '%s\n' "$rt_flags" | sed -n 's/.*--web-port \([0-9]*\).*/\1/p')" "$(printf '%s\n' "$rt_flags" | sed -n 's/.*--iface \([^ ]*\).*/\1/p')" \
		"$(inst_env "/var/lib/sanityprotocol/csqtt/$rt_id" CSQTT_WEB_SECRET_PATH)")
	[ -z "$rt_why" ] || rt_fail "$rt_why"
	# (in Docker no unit's ExecStartPost drops an update's record: a verified restart on the build `current` names does,
	# B13c review F2)
	if [ -n "${rt_ctr:-}" ]; then
		rm -f "$in_state/update.pending"
		# (it starts with the box from here on, one an earlier choice had switched off too)
		run_cmd docker update --restart=unless-stopped "$rt_ctr"
	fi
	aside_done
	run_phase "done" 100
	run_result ok "" ""
}

# ── convert: an instance of ours from its unit into Docker, or back (csqtt 2.6.1 item 10) ─────────────────────────────────
# Nothing of it moves: both modes run the same binary on the same state dir (dk_run mounts it at its own path), and the server's
# own lock on it (.server.lock) keeps a second one off. The file `docker` in the state dir, which tells every reader the mode,
# is the commit: put there by one rename, taken by one unlink. Until then the old one is stopped, never changed, and every way
# back is cv_undo. The guard, a unit that settles this run at a boot, stands from the first change to the last; the run's own
# unit starts it when the run dies (cmd_start). Its name holds no `csqtt`: nothing may take it for a server.
cv_load() {
	cv_id=$(plan id) cv_to=$(plan mode)
	inst_paths "$cv_id"
	case $cv_to in docker) cv_from=systemd ;; systemd) cv_from=docker ;; *) run_result failed-cleaned "bad mode $cv_to" "update the app" ;; esac
	cv_unit=/etc/systemd/system/$in_unit cv_ctr=sanity-csqtt-$cv_id
	# this run's own list, beside the instance's: only the commit writes that one
	MF=$RUN_DIR/manifest.json MF_ID=$cv_id MF_OBJECTS='' MF_HOST=''
	cv_def=$cv_unit
	[ "$(cv_mode)" != docker ] || cv_def=$in_state/docker
	# (the server's own tuning is off in a container alone, whose /proc/sys it cannot write)
	cv_flags=$(sed -n 's|^ExecStart=[^ ]*csqtt-server ||p' "$cv_def" 2>/dev/null | head -n 1 | sed 's/ --host-tuning [^ ]*//')
	cv_udp=$(printf '%s\n' "$cv_flags" | sed -n 's/.*--listen [^ ]*:\([0-9]*\).*/\1/p')
	cv_web=$(printf '%s\n' "$cv_flags" | sed -n 's/.*--web-port \([0-9]*\).*/\1/p')
	cv_iface=$(printf '%s\n' "$cv_flags" | sed -n 's/.*--iface \([^ ]*\).*/\1/p')
}
cv_mode() { if [ -f "$in_state/docker" ]; then echo docker; else echo systemd; fi; }
cv_running() {
	if [ "$1" = docker ]; then [ "$(docker inspect -f '{{.State.Running}}' "$cv_ctr" 2>/dev/null)" = true ]
	else systemctl is-active --quiet "$in_unit"; fi
}
cv_up() {
	if [ "$1" = docker ]; then run_cmd docker start "$cv_ctr"
	else run_cmd systemctl enable "$in_unit" && run_cmd systemctl start "$in_unit"; fi
}
cv_down() {  # (stopped by hand, a container stays down at a boot, as a disabled unit does)
	if [ "$1" = docker ]; then run_cmd docker stop -t 15 "$cv_ctr"
	else run_cmd systemctl disable "$in_unit" && run_cmd systemctl stop "$in_unit"; fi
}
cv_verify() {  # cv_verify <mode>: why it does not serve, or nothing
	cy_unit=$in_unit
	[ "$1" != docker ] || cy_unit=docker:$cv_ctr
	inst_verify "$cy_unit" "$cv_udp" "$cv_web" "$cv_iface" "$(inst_env "$in_state" CSQTT_WEB_SECRET_PATH)"
}
cv_lines() { if [ "$1" = docker ]; then dk_lines "$cv_ctr"; else inst_start_lines "$in_unit"; fi; }

# From the switch on, a docker command that hangs is a failure, and the old one comes back: after the first the others of the
# run fail at once (six waits in a row are nine minutes with no server), and the guard stays (cv_guard_done)
cv_bound() {
	rm -f "$RUN_DIR/silent"
	docker() {
		[ ! -e "$RUN_DIR/silent" ] || return 124
		timeout -k 5 90 docker "$@"
		cv_rc=$?
		case $cv_rc in 124 | 137) : >"$RUN_DIR/silent" ;; esac
		return $cv_rc
	}
}

cv_guard() {
	printf '[Unit]\nDescription=SanityProtocol csqtt: settles a move between Docker and systemd that was cut off\nWants=network-online.target\nAfter=network-online.target docker.service\n\n[Service]\nType=oneshot\nExecStart=/bin/sh -c "exec flock %s /bin/sh %s/run.sh settle %s"\n\n[Install]\nWantedBy=multi-user.target\n' \
		"$LOCK" "$RUN_DIR" "$RUN_ID" >"$CV_GUARD" && systemctl daemon-reload && systemctl enable "${CV_GUARD##*/}" >/dev/null 2>&1 && sync
}
# (no daemon-reload once it is gone: the guard's own settle would lose its unit, and with it the right to run past 90 s)
cv_guard_rm() {
	systemctl disable "${CV_GUARD##*/}" >/dev/null 2>&1
	rm -f "$CV_GUARD"
}
cv_again() { systemd-run --quiet --collect --on-active=60 systemctl start --no-block "${CV_GUARD##*/}" >/dev/null 2>&1; }
# all is done; but a silent Docker keeps what it was told to remove, and may yet start the container it was told to: again then
cv_guard_done() { if [ -e "$RUN_DIR/silent" ]; then cv_again; else cv_guard_rm; fi; }

# cv_env: the env as both readers read it alike: systemd takes double quotes off a value, Docker keeps them (a server moved from
# a stock install has them). Prints the key whose value has no such form, or nothing; the file is written only
# when it changes, and means the same to the running server
cv_env() {
	(umask 077 && awk -v sysd="$([ "$cv_from" = systemd ] && echo 1)" -v out="$in_state/env.new" '
		BEGIN {printf "" >out}
		/^[ \t]*([#;]|$)/ {next}
		{sub(/^[ \t]+/, ""); i = index($0, "="); k = i ? substr($0, 1, i - 1) : $0; v = i ? substr($0, i + 1) : ""
		 if (sysd) {sub(/[ \t]+$/, "", v); if (v ~ /^".*"$/ && length(v) > 1) v = substr(v, 2, length(v) - 2)}
		 if (!i || k !~ /^[A-Za-z_][A-Za-z0-9_]*$/ || v ~ /["\047\\]/ || v ~ /^[ \t]|[ \t]$/) {print k; exit 1}
		 print k "=" v >out}' "$in_state/env") || { rm -f "$in_state/env.new"; return 0; }
	if cmp -s "$in_state/env" "$in_state/env.new"; then rm -f "$in_state/env.new"; else mv -f "$in_state/env.new" "$in_state/env"; fi
}

# cv_undo: what this run made goes, the old one serves again; why it does not, in cv_why. The guard goes once it does. One that
# still runs is started too: a run cut inside cv_down leaves it disabled. A container's stop cut there may go on, and a start
# during it does nothing: so past the switch it is stopped to its end first. Its rules are its own affair: every start of the
# server sets what is missing, and one that is just starting has set them already
cv_undo() {
	[ "$cv_to" != docker ] || ! docker container inspect "$cv_ctr" >/dev/null 2>&1 || docker stop -t 15 "$cv_ctr" >/dev/null 2>&1
	mf_undo
	rm -f "$in_state/docker.new"
	host_undo
	if [ "$cv_from" = docker ] && [ -e "$RUN_DIR/switching" ]; then
		docker stop -t 15 "$cv_ctr" >/dev/null 2>&1 || { cv_why="Docker does not answer"; return 0; }
	fi
	cv_up "$cv_from" || { cv_why="sqc-$cv_id did not start: $(cv_lines "$cv_from")"; return 0; }
	cv_why=$(cv_verify "$cv_from")
	[ -n "$cv_why" ] || cv_guard_done
}

# cv_finish: after the commit, what is left of the old mode goes, and the instance's manifest names the new one
cv_finish() {
	cv_host=$(printf '%s\n%s\n' "$(mf_host_of "$in_state/manifest.json")" "$MF_HOST" | awk 'NF && !seen[$0]++')
	if [ "$cv_to" = docker ]; then
		rm -f "$cv_unit"
		systemctl daemon-reload
		systemctl reset-failed "$in_unit" >/dev/null 2>&1
		MF_OBJECTS="dir $in_state
image $(sed -n 's/^# rootfs //p' "$in_state/docker")
image $(sed -n 's/^# image //p' "$in_state/docker")
dir $in_root
container $cv_ctr"
	else
		inst_ctr_gone "$cv_ctr"
		MF_OBJECTS="dir $in_state
dir $in_root
unit $cv_unit"
	fi
	# (it names the run that made the instance, not this one)
	cv_run=$(sed -n 's/.*"run":"\([a-z0-9-]*\)".*/\1/p' "$in_state/manifest.json")
	MF=$in_state/manifest.json MF_HOST=$cv_host
	(RUN_ID=${cv_run:-$RUN_ID} && mf_write)
	cv_guard_done
}

action_convert() {
	cv_load
	run_phase prepare 10
	[ -f "$in_state/manifest.json" ] && [ -L "$in_root/current" ] && [ ! -f "$in_state/unit.saved" ] && [ -n "$cv_udp" ] ||
		run_result failed-cleaned "sqc-$cv_id is not installed here" "check again"
	[ "$(cv_mode)" = "$cv_from" ] || run_result failed-cleaned "sqc-$cv_id is in that mode already" "check again"
	[ ! -f "$in_state/update.pending" ] || run_result failed-cleaned "an update of sqc-$cv_id was left unfinished" "«Починить», then try again"
	[ "$cv_from" = systemd ] || dk_answers || run_result failed-cleaned "Docker does not answer" "check Docker on the box"
	# (it must serve now: there is nothing to go back to otherwise)
	cv_why=$(cv_verify "$cv_from")
	[ -z "$cv_why" ] || run_result failed-cleaned "sqc-$cv_id does not serve now: $cv_why" "start it, then try again"
	inst_env_main_out "$in_state" "$in_root/current/csqtt-server" >/dev/null
	cv_key=$(cv_env)
	[ -z "$cv_key" ] || run_result failed-cleaned "its env sets $cv_key in a form Docker and systemd read differently" "check again"
	if [ "$cv_from" = systemd ]; then
		cv_why=$(inst_form_why "$cv_id" env-judged)
		[ -z "$cv_why" ] || run_result failed-cleaned "the unit of sqc-$cv_id does not start it as the app's do: $cv_why" "check again"
	fi
	action_cleanup() { cv_undo; }
	cr_fail() {
		if [ ! -e "$RUN_DIR/switching" ]; then
			action_cleanup
			run_result failed-cleaned "$1" "${2:-check again}"
		fi
		run_phase "roll back" 90
		# (for a settle after this run: why it was undone)
		(umask 077 && printf '%s\n' "$1" | run_redact >"$RUN_DIR/why")
		cv_undo
		[ -z "$cv_why" ] || run_result failed-not-rolled-back "$1; the rollback did not serve either: $cv_why" "read its journal («Журнал»)"
		run_result failed-rolled-back "$1" "it runs as it did before"
	}
	cv_guard || { cv_guard_rm; run_result failed-cleaned "cannot write $CV_GUARD" "check the box's disk"; }
	if [ "$cv_to" = docker ]; then
		command -v docker >/dev/null 2>&1 || cr_fail "Docker is not installed here" "install Docker, then try again"
		dk_daemon
		cv_rootfs=sanity-csqtt-rootfs:$(printf '%.8s' "$(plan rootfs_sha256)")
		cv_image=sanity-csqtt:$(basename "$(readlink "$in_root/current")")
		dk_rootfs "$(plan rootfs_sha256)" "$(plan rootfs_url)"
		dk_image "$cv_rootfs" "$cv_image" "$in_root/current/csqtt-server"
		cv_flags="$cv_flags --host-tuning off"
		# shellcheck disable=SC2086 # the instance's own flags
		cv_said=$(docker run --rm --network none "$cv_image" /opt/sanityprotocol/csqtt-server $cv_flags --version 2>&1 | head -n 1)
		# shellcheck disable=SC2086 # the instance's own flags
		[ "$cv_said" = "$("$in_root/current/csqtt-server" $cv_flags --version 2>&1 | head -n 1)" ] ||
			cr_fail "the core does not run in its image: $cv_said" "check the box's architecture"
		run_safe_point
		host_sysctl tuning
		cv_fw=none
		[ ! -f "$in_state/open.sh" ] || cv_fw=iptables
		docker rm -f "$cv_ctr" >/dev/null 2>&1
		mf_add container "$cv_ctr"
		# shellcheck disable=SC2086 # the instance's own flags
		DK_DO=create run_cmd dk_run "$cv_ctr" "$cv_image" "$in_state" "$cv_fw" $cv_flags || cr_fail "Docker would not make $cv_ctr"
		printf '# docker %s\n# image %s\n# rootfs %s\nExecStart=/opt/sanityprotocol/csqtt-server %s\n' "$cv_ctr" "$cv_image" "$cv_rootfs" \
			"$cv_flags" >"$in_state/docker.new" || cr_fail "cannot write $in_state/docker"
	else
		cv_open=''
		if [ -f "$in_state/open.sh" ]; then
			cv_open="$cv_udp/udp"
			printf '%s\n' "$cv_flags" | grep -qE -- '--web-bind 127\.0\.0\.1( |$)' || cv_open="$cv_open $cv_web/tcp"
			cv_open=$(inst_open_sh "$cv_id" "$in_state" "$cv_open") || cr_fail "cannot write $in_state/open.sh"
		fi
		mf_add unit "$cv_unit"
		inst_unit_text "$cv_id" "$in_root" "$in_state" "$cv_flags" "$cv_open" >"$cv_unit" || cr_fail "cannot write $in_unit"
		systemctl daemon-reload
	fi
	run_safe_point

	run_phase switch 60
	: >"$RUN_DIR/switching"
	sync
	cv_bound
	cv_down "$cv_from" || cr_fail "sqc-$cv_id would not stop"
	cv_up "$cv_to" || cr_fail "sqc-$cv_id did not start: $(cv_lines "$cv_to")"
	run_phase verify 80
	cv_why=$(cv_verify "$cv_to")
	[ -z "$cv_why" ] || cr_fail "sqc-$cv_id does not serve in its new mode: $cv_why"
	if [ "$cv_to" = docker ]; then mv -f "$in_state/docker.new" "$in_state/docker"; else rm -f "$in_state/docker"; fi ||
		cr_fail "cannot write $in_state/docker"
	sync
	cv_finish
	run_phase "done" 100
	run_result ok "" "read the connection back"
}

# settle <run id>: a convert that was cut off (a reboot, a kill), by its guard, or by a later run before its own work: finished
# when its commit was made, undone otherwise. Its result goes into the cut run's own log
cmd_settle() {
	[ -f "$CV_GUARD" ] || exit 0
	RUN_ID=$1
	RUN_DIR=$(run_dir "$RUN_ID")
	RUN_LOG=$RUN_DIR/log
	[ -f "$RUN_DIR/plan" ] || { cv_guard_rm; exit 0; }
	cv_load
	# (removed since, by a run that went on past a settle that failed)
	[ -f "$in_state/manifest.json" ] && [ ! -f "$in_state/unit.saved" ] || { cv_guard_rm; exit 0; }
	# Docker went silent on this move and still is: a server that is in Docker, or runs without it, waits for it with one question
	# a minute and no line in the log. (One that is stopped or gone is not waited for)
	if [ -e "$RUN_DIR/silent" ] && { [ "$(cv_mode)" = docker ] || cv_running systemd; } && systemctl is-active --quiet docker.service && ! dk_answers; then
		cv_again
		exit 0
	fi
	cv_bound
	cs_why=$(cat "$RUN_DIR/why" 2>/dev/null)
	cs_why=${cs_why:-the move was cut off}
	[ -e "$RUN_DIR/said" ] || run_phase recover 90
	if [ -f "$MF" ]; then
		MF_OBJECTS=$(mf_objects_of "$MF" | mf_objects_ours "$cv_id") MF_HOST=$(mf_host_of "$MF")
	fi
	if [ "$(cv_mode)" = "$cv_to" ]; then
		cv_running "$cv_to" || cv_up "$cv_to"
		cv_finish
		cs_once ok
		run_result ok "" "the move cut off before is finished: read the connection back"
	fi
	cv_undo
	if [ -n "$cv_why" ]; then
		# nothing serves (Docker down, a full disk): again in a minute, until it does
		cv_running "$cv_from" || cv_again
		cs_why="$cs_why; the rollback did not serve either: $cv_why"
		cs_once "$cs_why"
		run_result failed-not-rolled-back "$cs_why" "read its journal («Журнал»)"
	fi
	cs_once "back: $cs_why"
	run_result failed-rolled-back "$cs_why" "it runs as it did before"
}
# cs_once <end>: ends here when the try before this one ended the same: each end is one line in the log, not one a try
cs_once() {
	[ "$(cat "$RUN_DIR/said" 2>/dev/null)" != "$1" ] || exit 0
	(umask 077 && printf '%s\n' "$1" >"$RUN_DIR/said")
}

# ── remove-foreign: a stock systemd install (P2-PLAN §3 B11b; APP-PLAN §6.10; M-116, M-120, M-126, M-131) ────────────────
# Every object the plan names is checked against its stock role's own namespace before anything changes (server-footprints.md
# §1.6, §1.7), so a plan cannot widen it; a path is never followed through a link: a symlinked config dir loses its link,
# never its target. Rules go by their tag, each line as iptables prints it; the untagged FORWARD RELATED,ESTABLISHED rule and
# the LE lineage only when the plan says this is the last stock install.
fr_ok() {  # fr_ok <role> <kind> <name>
	case "$1 $2 $3" in
	"main unit csqtt.service" | "main unit csqtt-docker-prereq.service" | "main unit csqtt-letsencrypt.service" | \
		"main unit csqtt-letsencrypt.timer") ;;
	"side unit csqtt25.service" | "side unit csqtt25-docker-prereq.service" | "side unit csqtt25-letsencrypt.service" | \
		"side unit csqtt25-letsencrypt.timer") ;;
	"main path /usr/local/bin/csqtt" | "main path /usr/local/lib/csqtt" | "main path /usr/local/lib/csqtt-letsencrypt-renew.sh" | \
		"main path /opt/csqtt-certbot" | "main path /run/csqtt" | "main path /etc/sysctl.d/99-csqtt.conf" | \
		"main path /etc/sysctl.d/99-csqtt-udp-buffers.conf" | "main path /var/log/csqtt-install.log") ;;
	"side path /usr/local/lib/csqtt25" | "side path /opt/csqtt25-certbot" | "side path /run/csqtt25" | \
		"side path /etc/sysctl.d/99-csqtt25.conf" | "side path /etc/sysctl.d/99-csqtt25-udp-buffers.conf" | \
		"side path /var/log/csqtt25-install.log") ;;
	"main store /etc/csqtt" | "side store /etc/csqtt25") ;;
	"main tag CSQTT_MANAGED" | "main tag CSQTT_TPROXY" | "side tag CSQTT25_MANAGED" | "side tag CSQTT25_TPROXY") ;;
	"main table 30001" | "main table 1066" | "side table 30002") ;;
	# a stock Docker install's (P2 B13b): its container by its role's name, its repository's images (a plain tag)
	"main container csqtt" | "side container csqtt25") ;;
	"main image csqtt:"* | "side image csqtt25:"*)
		case ${3#*:} in '' | *[!A-Za-z0-9._-]*) return 1 ;; esac ;;
	"main lineage "* | "side lineage "*)
		case $3 in csqtt-ip-*[!0-9-]* | csqtt-ip-) return 1 ;; csqtt-ip-*) ;; *) return 1 ;; esac ;;
	*) return 1 ;;
	esac
}

# fr_stop_unit <unit>: a stock unit disabled and stopped. Its Docker prereq is RequiredBy=docker.service: its links go first, by
# hand too as the stock deploy's own removal takes them (one its [Install] no longer names would stay, and Docker would
# require a unit that is gone at the next boot: B14), and it is stopped only once Docker no longer requires it (a stop through
# that link would stop Docker, with every container on the box: P2 B13b)
fr_stop_unit() {
	case $1 in
	*-docker-prereq.service)
		run_cmd systemctl disable "$1"
		rm -f "/etc/systemd/system/docker.service.requires/$1" "/etc/systemd/system/docker.service.wants/$1"
		systemctl daemon-reload
		case " $(systemctl show -p Requires -p BindsTo --value docker.service 2>/dev/null | tr '\n' ' ') " in
		*" $1 "*) ;;
		*) run_cmd systemctl stop "$1" ;;
		esac
		;;
	*) run_cmd systemctl disable --now "$1" ;;
	esac
}

# fr_stop_containers <key prefix>: a stock Docker install's container, its restart policy off first (nothing starts it again),
# then stopped gracefully (its server takes its own rules) (P2 B13b); 1: one would not stop
fr_stop_containers() {
	for fs_c in $(plan "$1containers" | tr , ' '); do
		docker container inspect "$fs_c" >/dev/null 2>&1 || continue
		run_cmd docker update --restart=no "$fs_c" || return 1
		run_cmd docker stop -t 15 "$fs_c" || return 1
	done
	return 0
}

fr_rm() {  # fr_rm <path>: a link is unlinked; a directory goes with what is in it (rm never follows a link inside it)
	if [ -L "$1" ]; then rm -f "$1"
	elif [ -d "$1" ]; then rm -rf "$1"
	elif [ -e "$1" ]; then rm -f "$1"
	fi
}

# fr_sweep_tag <tag>: its rules, v4 and v6, every table, as iptables prints them; never an INPUT rule that opens a port sshd
# listens on (2.0.0's deploy tagged its SSH opening: on a box whose INPUT drops, taking it would end every new SSH login)
fr_sweep_tag() {
	fs_ssh=$(ss -Hltnp 2>/dev/null | awk '/"sshd"/ {n = split($4, a, ":"); print a[n]}' | sort -u | tr '\n' '|')
	for fs_ipt in iptables ip6tables; do
		command -v $fs_ipt >/dev/null 2>&1 || continue
		for fs_t in filter nat mangle raw; do
			$fs_ipt -w 5 -t $fs_t -S 2>/dev/null | grep '^-A ' | grep -E -- "--comment \"?$1([:\" ]|\$)" |
				{ if [ -n "$fs_ssh" ]; then grep -vE -- "^-A INPUT .*--dport (${fs_ssh%|})( |\$)"; else cat; fi; } | sed 's/^-A /-D /' |
				while read -r fs_rule; do eval "$fs_ipt -w 5 -t $fs_t $fs_rule" 2>/dev/null; done
		done
	done
	return 0
}

# fr_validate <role> <key prefix>: every object a plan names (under its keys <prefix>units, …), in the role's namespace,
# checked before anything changes (the move's are under move_)
fr_validate() {
	case $1 in main | side) ;; *) run_result failed-cleaned "bad role $1" "update the app" ;; esac
	for fr_kind in unit path tag table container image; do
		for fr_v in $(plan "$2${fr_kind}s" | tr , ' '); do
			fr_ok "$1" "$fr_kind" "$fr_v" || run_result failed-cleaned "$fr_v is not the stock $1 install's" "update the app"
		done
	done
	for fr_v in $(plan "$2lineage" | tr , ' '); do
		fr_ok "$1" lineage "$fr_v" || run_result failed-cleaned "$fr_v is not a stock certificate" "update the app"
	done
	fr_v=$(plan "$2store")
	[ -z "$fr_v" ] || fr_ok "$1" store "$fr_v" || run_result failed-cleaned "$fr_v is not the stock $1 store" "update the app"
}

# fr_outside <role>: the pids of its binary still running once its units are stopped (M-120: a server that outlived its unit
# keeps its port and TUN, and nothing of it is deleted under it); empty when none
fr_outside() {
	case $1 in main) fr_bin=/usr/local/bin/csqtt ;; *) fr_bin=/usr/local/lib/csqtt25/csqtt25 ;; esac
	fr_live=''
	for fr_pid in $(pgrep -x "${fr_bin##*/}" 2>/dev/null); do
		[ "$(readlink "/proc/$fr_pid/exe" 2>/dev/null)" != "$fr_bin" ] || fr_live="$fr_live $fr_pid"
	done
	printf '%s' "$fr_live"
}

# fr_keep_floors <key prefix>: an instance of ours on the box leans on the stock sysctl files this removal deletes (our create
# records a floor only where the live value was below it, and the stock 2.5 files set exactly our floors: B11b review F1).
# Each floor they set that our drop-in lacks goes into it at its live value, recorded so (the value it was is the value it
# is): it survives the next boot, and a later last removal of ours writes nothing back
fr_keep_floors() {
	# (one in Docker by its docker file, as the drop-in's rule counts it: B13b review F1)
	for fk_u in /etc/systemd/system/sanity-csqtt-*.service /var/lib/sanityprotocol/csqtt/*/docker; do [ -f "$fk_u" ] && break; fk_u=''; done
	[ -n "$fk_u" ] || return 0
	for fk_p in $(plan "$1paths" | tr , ' '); do
		case $fk_p in /etc/sysctl.d/*.conf) [ -f "$fk_p" ] || continue ;; *) continue ;; esac
		for fk_k in $(sed -n 's/^[[:space:]]*\([a-z0-9_.]*\)[[:space:]]*=.*/\1/p' "$fk_p"); do
			printf '%s\n' "$HOST_FLOORS" | awk '{print $1}' | grep -qxF "$fk_k" || continue
			! grep -q "^$fk_k = " "$HOST_DROPIN" 2>/dev/null || continue
			fk_v=$(sysctl -n "$fk_k" 2>/dev/null | tr -s '\t ' '  ')
			[ -n "$fk_v" ] || continue
			[ -f "$HOST_DROPIN" ] ||
				printf '# SanityProtocol csqtt (APP-PLAN §6.9): forwarding and raise-only floors; each raised from the value above it\n' >"$HOST_DROPIN"
			printf '# %s was %s\n%s = %s\n' "$fk_k" "$fk_v" "$fk_k" "$fk_v" >>"$HOST_DROPIN"
		done
	done
	return 0
}

# fr_take <key prefix> <purge>: the stock install's objects (after fr_validate, its units stopped and disabled, nothing of it
# left running): its unit files, its tagged rules, its routing, its paths (the floors its sysctl files set kept for an instance
# of ours first), what all stock installs share when the plan says this is the last, its store only with <purge>
fr_take() {
	# only the stock deploy's own unit files; a unit packaged elsewhere is not its to delete
	for fr_u in $(plan "$1units" | tr , ' '); do rm -f "/etc/systemd/system/$fr_u"; done
	systemctl daemon-reload
	for fr_u in $(plan "$1units" | tr , ' '); do systemctl reset-failed "$fr_u" >/dev/null 2>&1; done
	# a stock Docker install's container and images (an image another container still uses is Docker's to keep) (P2 B13b)
	for fr_v in $(plan "$1containers" | tr , ' '); do docker rm -f "$fr_v" >/dev/null 2>&1; rm -f "$MV_STOCK$fr_v"; done
	for fr_v in $(plan "$1images" | tr , ' '); do docker image rm "$fr_v" >/dev/null 2>&1; done
	for fr_v in $(plan "$1tags" | tr , ' '); do fr_sweep_tag "$fr_v"; done
	for fr_v in $(plan "$1tables" | tr , ' '); do
		while ip rule del table "$fr_v" 2>/dev/null; do :; done
		ip route flush table "$fr_v" 2>/dev/null
	done
	fr_keep_floors "$1"
	for fr_v in $(plan "$1paths" | tr , ' '); do fr_rm "$fr_v"; done
	if [ "$(plan "$1untagged")" = 1 ]; then
		iptables -w 5 -D FORWARD -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null
		ip6tables -w 5 -D FORWARD -m conntrack --ctstate RELATED,ESTABLISHED -j ACCEPT 2>/dev/null
	fi
	for fr_v in $(plan "$1lineage" | tr , ' '); do
		fr_rm "/etc/letsencrypt/live/$fr_v"
		fr_rm "/etc/letsencrypt/archive/$fr_v"
		fr_rm "/etc/letsencrypt/renewal/$fr_v.conf"
	done
	fr_v=$(plan "$1store")
	[ "$2" != 1 ] || [ -z "$fr_v" ] || fr_rm "$fr_v"
	return 0
}

action_remove_foreign() {
	fr_role=$(plan role) fr_purge=$(plan purge) fr_store=$(plan store)
	fr_validate "$fr_role" ""
	run_phase stop 20
	: >"$RUN_DIR/switching"
	for fr_u in $(plan units | tr , ' '); do fr_stop_unit "$fr_u"; done
	fr_stop_containers "" || run_result failed-not-rolled-back "the stock $fr_role container would not stop" \
		"stop it, then remove again: its restart policy is off and its units disabled, nothing else changed"
	fr_live=$(fr_outside "$fr_role")
	[ -z "$fr_live" ] || run_result failed-not-rolled-back "the stock $fr_role binary still runs outside its unit (pid$fr_live)" \
		"stop it, then remove again: its units are disabled, nothing else changed"
	run_phase remove 50
	fr_take "" "$fr_purge"
	# our drop-in, kept for a csqtt server that ran beside our last instance (B11a verify N1), goes once none runs
	host_dropin_drop
	run_phase "done" 100
	if [ "$fr_purge" = 1 ]; then run_result ok "" "the stock $fr_role install is gone, its clients with it"; fi
	run_result ok "" "the stock $fr_role install is gone; its store stays in ${fr_store:-its place}"
}

# ── le: the panel's certificate from Let's Encrypt (P2 B14; P2-PLAN B14 "as designed"; M-119, M-135) ───────────────────────
# A certificate for the address an instance's panel is opened at (the plan's panel_host; CREATE-NEW-PLAN §1.3): for an IPv4
# address one on the short-lived profile (about 6 days, lineage ip-<a-b-c-d>), for a domain name one on the default profile
# (90 days, lineage dns-<name>). In a run of its own after a create, a move or a restore ended ok (a cut here never undoes a
# verified instance), and again at will. Our ACME state is ours alone: the distro's certbot.timer renews /etc/letsencrypt with
# its own config and hooks, and a stock removal takes csqtt-ip-* there. One lineage per address for all our instances on it;
# our timer renews it, and the server reloads it on SIGUSR1: no client is cut.
LE_DIR=/var/lib/sanityprotocol/letsencrypt
LE_VENV=/opt/sanityprotocol/certbot
LE_HOOK=$LE_VENV/le-hook.sh
LE_CERTBOT=5.10.0

# the hook our issuance and our timer share (it runs with no run.sh beside it): TCP 80 opened for a challenge where the box's
# INPUT is closed and closed again after (only what was closed), a lineage copied into every live instance that uses it with its
# server told to reload, and the renewal itself, isolated from the host's certbot setup (M-135)
le_hook_text() {
	cat <<'EOF'
#!/bin/sh
# SanityProtocol csqtt (P2 B14): our Let's Encrypt certificates, renewed by sanity-csqtt-le.timer
LE_DIR=${LE_DIR:-/var/lib/sanityprotocol/letsencrypt}
SQC_DIR=${SQC_DIR:-/var/lib/sanityprotocol/csqtt}
LE_VENV=${LE_VENV:-/opt/sanityprotocol/certbot}
LE_HOST_INI=${LE_HOST_INI:-/etc/letsencrypt/cli.ini}
[ ! -f "$LE_DIR/acme-ca.pem" ] || export REQUESTS_CA_BUNDLE="$LE_DIR/acme-ca.pem"
fw() {
	if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | head -n 1 | grep -q 'Status: active'; then echo ufw
	elif [ "$(systemctl is-active firewalld 2>/dev/null)" = active ]; then echo firewalld
	elif iptables -w 5 -S INPUT 2>/dev/null | awk '$1 == "-P" && ($3 == "DROP" || $3 == "REJECT") {d = 1}
		$1 == "-A" && $3 == "-j" && ($4 == "DROP" || $4 == "REJECT") {d = 1} END {exit !d}'; then echo iptables
	else echo none; fi
}
case ${1:-} in
open)
	# (the rule itself is asked, never the note alone: a reboot drops a runtime rule and keeps the note, B14 review F5)
	case $(fw) in
	ufw) ufw status 2>/dev/null | grep -qE '^80/tcp[[:space:]]+ALLOW[[:space:]]+Anywhere([[:space:]]|$)' ||
		{ ufw allow 80/tcp comment sanity-csqtt-le >/dev/null && echo ufw >"$LE_DIR/port80"; } ;;
	firewalld) z=$(firewall-cmd --get-default-zone 2>/dev/null)
		firewall-cmd -q --zone="$z" --query-port=80/tcp 2>/dev/null ||
			{ firewall-cmd -q --zone="$z" --add-port=80/tcp && echo "firewalld $z" >"$LE_DIR/port80"; } ;;
	iptables) iptables -w 5 -C INPUT -p tcp --dport 80 -m comment --comment SANITY_CSQTT_LE -j ACCEPT 2>/dev/null ||
		{ iptables -w 5 -I INPUT -p tcp --dport 80 -m comment --comment SANITY_CSQTT_LE -j ACCEPT && echo iptables >"$LE_DIR/port80"; } ;;
	esac
	exit 0 ;;
close)
	[ -f "$LE_DIR/port80" ] || exit 0
	read -r m z <"$LE_DIR/port80"
	case $m in
	ufw) ufw delete allow 80/tcp >/dev/null 2>&1 ;;
	firewalld) firewall-cmd -q --zone="$z" --remove-port=80/tcp 2>/dev/null ;;
	iptables) while iptables -w 5 -D INPUT -p tcp --dport 80 -m comment --comment SANITY_CSQTT_LE -j ACCEPT 2>/dev/null; do :; done ;;
	esac
	rm -f "$LE_DIR/port80"
	exit 0 ;;
deploy)
	n=${RENEWED_LINEAGE:-${2:-}}
	n=${n##*/}
	[ -n "$n" ] && [ -s "$LE_DIR/live/$n/fullchain.pem" ] && [ -s "$LE_DIR/live/$n/privkey.pem" ] || exit 1
	for d in "$SQC_DIR"/*/; do
		d=${d%/}
		[ "$(cat "$d/le" 2>/dev/null)" = "$n" ] && [ ! -f "$d/unit.saved" ] || continue
		{ cp "$LE_DIR/live/$n/fullchain.pem" "$d/web_cert.pem.new" && (umask 077 && cat "$LE_DIR/live/$n/privkey.pem" >"$d/web_key.pem.new") &&
			mv -f "$d/web_key.pem.new" "$d/web_key.pem" && mv -f "$d/web_cert.pem.new" "$d/web_cert.pem"; } ||
			{ logger -t sanity-csqtt-le "cannot install $n into $d"; continue; }
		i=${d##*/}
		if [ -f "$d/docker" ]; then
			# (a stopped Docker is not started through its socket for this: its container is down with it, B13c review F4)
			systemctl is-active --quiet docker.service || continue
			docker kill -s USR1 "sanity-csqtt-$i" >/dev/null 2>&1 || logger -t sanity-csqtt-le "cannot signal sanity-csqtt-$i"
		else
			# (its main process by its pid: systemctl kill's --kill-whom= came in systemd 252, B14 review F1; a stopped server
			# reads the files at its next start)
			p=$(systemctl show -p MainPID --value "sanity-csqtt-$i.service" 2>/dev/null)
			[ "${p:-0}" -gt 0 ] 2>/dev/null || continue
			kill -USR1 "$p" || logger -t sanity-csqtt-le "cannot signal sanity-csqtt-$i.service"
		fi
	done
	exit 0 ;;
certbot)
	# our certbot alone (M-135): no host config and no directory hooks; configargparse opens /etc/letsencrypt/cli.ini and
	# $XDG_CONFIG_HOME's whatever --config says, so the first is hidden in a mount namespace of its own (the host's certbot still
	# reads it) and the second is ours (B14 review F2)
	shift
	export XDG_CONFIG_HOME="$LE_DIR"
	set -- "$LE_VENV/bin/certbot" --config /dev/null --no-directory-hooks --config-dir "$LE_DIR" \
		--work-dir "$LE_DIR/work" --logs-dir "$LE_DIR/logs" "$@"
	# (where root may make no mount namespace, a restricted LXC or OpenVZ VPS, or the bind fails, the host's cli.ini applies as it
	# always did: B14 verify)
	[ -e "$LE_HOST_INI" ] && unshare -m true 2>/dev/null || exec "$@"
	exec unshare -m sh -c 'mount --bind /dev/null "$0" 2>/dev/null; exec "$@"' "$LE_HOST_INI" "$@" ;;
renew)
	exec "$0" certbot renew --non-interactive --pre-hook "$0 open" --post-hook "$0 close" --deploy-hook "$0 deploy" ;;
esac
exit 2
EOF
}

# le_venv: our certbot in its venv (one per box), pinned when it is made; one there that works with --ip-address stays (the venv
# holds the renewal's hook too: made again only when it does not work, never under the other instances' renewals). Its cause in
# le_why when it cannot be had (called as it is, never in a subshell: a cancel in its lock wait ends the run, B14 review F3)
le_venv() {
	le_why=''
	[ ! -x "$LE_VENV/bin/certbot" ] || ! "$LE_VENV/bin/certbot" certonly --help all 2>&1 | grep -q -- --ip-address || return 0
	command -v python3 >/dev/null 2>&1 || { le_why="python3 is not installed"; return 1; }
	python3 -c 'import sys; sys.exit(sys.version_info < (3, 10))' 2>/dev/null ||
		{ le_why="$(python3 -V 2>&1) is older than 3.10, which certbot $LE_CERTBOT needs"; return 1; }
	if ! python3 -c 'import ensurepip, venv' 2>/dev/null; then
		# python3-venv by the package manager, kept as B9's iptables is (a package installed stays)
		if command -v apt-get >/dev/null 2>&1; then
			host_lock_wait || { le_why="the package lock stays held ($(apt_lock_holder))"; return 1; }
			run_cmd env DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends python3-venv </dev/null ||
				{ run_cmd env DEBIAN_FRONTEND=noninteractive apt-get update -q </dev/null &&
					run_cmd env DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends python3-venv </dev/null; }
		elif command -v dnf >/dev/null 2>&1; then
			run_cmd dnf install -y -q python3 </dev/null
		fi
		python3 -c 'import ensurepip, venv' 2>/dev/null || { le_why="python3-venv could not be installed"; return 1; }
	fi
	# (a venv is not relocatable: made in its place, removed whole when it fails)
	rm -rf "$LE_VENV"
	python3 -m venv "$LE_VENV" >"$RUN_DIR/pip.log" 2>&1 || { rm -rf "$LE_VENV"; le_why="python3 could not make a venv"; return 1; }
	# (a source the plan names: the zoo's wheelhouse; pip ignores a plain-HTTP one unless its host is named trusted)
	le_src='' le_links=$(plan pip_find_links)
	if [ -n "$le_links" ]; then
		le_src="--no-index --find-links $le_links"
		case $le_links in http://*) le_host=${le_links#http://} && le_src="$le_src --trusted-host ${le_host%%[:/]*}" ;; esac
	fi
	# shellcheck disable=SC2086 # the source's words
	if ! timeout 600 "$LE_VENV/bin/pip" install --disable-pip-version-check --no-cache-dir --timeout 60 $le_src \
		"certbot==$LE_CERTBOT" >>"$RUN_DIR/pip.log" 2>&1; then
		le_why="certbot $LE_CERTBOT could not be installed: $(tail -n 2 "$RUN_DIR/pip.log" | tr '\n' ' ' | cut -c1-240)"
		rm -rf "$LE_VENV"
		return 1
	fi
	"$LE_VENV/bin/certbot" certonly --help all 2>&1 | grep -q -- --ip-address ||
		{ rm -rf "$LE_VENV"; le_why="certbot $LE_CERTBOT has no --ip-address"; return 1; }
}

# le_drop <state dir>: the instance's lineage reference gone, and its lineage with it once no other instance follows that one;
# with the last live one our timer, its units, the venv and the ACME state go (as the drop-in's rule: nothing of ours stays
# behind for nobody). A kept store drops it too: «Восстановить» gets its certificate again
le_drop() {
	ld_n=$(cat "$1/le" 2>/dev/null)
	rm -f "$1/le"
	ld_live=0 ld_same=0
	for ld_f in /var/lib/sanityprotocol/csqtt/*/le; do
		[ -f "$ld_f" ] || continue
		ld_live=1
		[ "$(cat "$ld_f" 2>/dev/null)" != "$ld_n" ] || ld_same=1
	done
	if [ $ld_live = 1 ]; then
		# another instance has a certificate, so the timer and the rest stay; this one's lineage goes when none of them follows
		# it (two instances on two addresses: a name beside an address, CREATE-NEW-PLAN §1.3): the timer renews no certificate
		# for nobody, and never fails at every run for a name that has moved away since
		case $ld_same$ld_n in
		*/*) ;;
		0ip-* | 0dns-*) rm -rf "$LE_DIR/live/$ld_n" "$LE_DIR/archive/$ld_n" "$LE_DIR/renewal/$ld_n.conf" ;;
		esac
		return 0
	fi
	[ -e /etc/systemd/system/sanity-csqtt-le.timer ] || [ -e "$LE_VENV" ] || [ -e "$LE_DIR" ] || return 0
	systemctl disable --now sanity-csqtt-le.timer >/dev/null 2>&1
	systemctl stop sanity-csqtt-le.service >/dev/null 2>&1
	[ ! -x "$LE_HOOK" ] || "$LE_HOOK" close
	rm -f /etc/systemd/system/sanity-csqtt-le.timer /etc/systemd/system/sanity-csqtt-le.service
	systemctl daemon-reload
	systemctl reset-failed sanity-csqtt-le.service sanity-csqtt-le.timer >/dev/null 2>&1
	rm -rf "$LE_VENV" "$LE_DIR"
	return 0
}

# le_keep <cause> <next>: the run ends ok with the panel on a certificate of its own. A short-lived one nothing here renews (a
# moved store's Let's Encrypt one, a restored one's) gives way to a self-signed one made as the server makes its own, so the panel
# never serves one that expires in days; a certificate of the user's, long-lived, stays (B14 review F4)
le_keep() {
	if [ ! -f "$in_state/le" ] && command -v openssl >/dev/null 2>&1; then
		lk_from=$(openssl x509 -noout -startdate -in "$in_state/web_cert.pem" 2>/dev/null | sed 's/^notBefore=//')
		lk_to=$(openssl x509 -noout -enddate -in "$in_state/web_cert.pem" 2>/dev/null | sed 's/^notAfter=//')
		lk_days=$(( ($(date -d "$lk_to" +%s 2>/dev/null || echo 0) - $(date -d "$lk_from" +%s 2>/dev/null || echo 0)) / 86400 ))
		if [ -n "$lk_from" ] && [ "$lk_days" -lt 10 ]; then
			# (the panel's address as what it is: a domain a DNS name, an IPv4 address an IP) its subject and its only name, as
			# the server's own has it: no localhost, nothing that names a library (card p3-panel-no-fingerprint)
			lk_cn=localhost lk_san=
			case $(le_kind "$le_panel") in
			dns) lk_cn=$le_panel lk_san="subjectAltName=DNS:$le_panel" ;;
			ip) lk_cn=$le_panel lk_san="subjectAltName=IP:$le_panel" ;;
			esac
			(umask 077 && openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 3650 -subj "/CN=$lk_cn" \
				${lk_san:+-addext "$lk_san"} -keyout "$in_state/web_key.pem.new" -out "$in_state/web_cert.pem.new" >/dev/null 2>&1) &&
				chmod 644 "$in_state/web_cert.pem.new" && mv -f "$in_state/web_key.pem.new" "$in_state/web_key.pem" &&
				mv -f "$in_state/web_cert.pem.new" "$in_state/web_cert.pem" && le_signal
		fi
	fi
	run_result ok "the panel keeps its own certificate: $1" "$2"
}

# le_kind <address, lowercase>: what it is certified as: `ip` an IPv4 address (four numbers; one past 255 is certbot's to
# refuse), `dns` a domain name (two labels or more, the last no number: the engine's own rule, Addresses.isName); nothing,
# and a failure, for anything else
le_kind() {
	case $1 in
	'' | *[!a-z0-9.-]* | *..* | .* | *. | -* | *.-* | *-.* | *-) return 1 ;;
	*[!0-9.]*) case "$1 ${1##*.}" in *.*" "*[a-z]*) echo dns ;; *) return 1 ;; esac ;;
	*.*.*.*.*) return 1 ;;
	*.*.*.*) echo ip ;;
	*) return 1 ;;
	esac
}

# le_signal: the instance's server told to read its certificate again (SIGUSR1: no client is cut)
le_signal() {
	if [ -f "$in_state/docker" ]; then
		# (a stopped Docker is not started through its socket for this, as the hook's: B14 verify)
		systemctl is-active --quiet docker.service || return 0
		docker kill -s USR1 "sanity-csqtt-$le_id" >/dev/null 2>&1
	else
		ls_p=$(systemctl show -p MainPID --value "$in_unit" 2>/dev/null)
		[ "${ls_p:-0}" -le 0 ] 2>/dev/null || kill -USR1 "$ls_p" 2>/dev/null
	fi
	return 0
}

# tls_serves <unit or docker file> <chain>: whether the panel shows that certificate, asked for up to ten seconds; no openssl
# here: taken as it is
tls_serves() {
	ts_want=$(openssl x509 -noout -fingerprint -sha256 -in "$2" 2>/dev/null)
	[ -n "$ts_want" ] || return 0
	ts_web=$(sed -n 's/.*--web-port \([0-9]*\).*/\1/p' "$1" | head -n 1)
	ts_at=$(sed -n 's/.*--web-bind \([^ ]*\).*/\1/p' "$1" | head -n 1)
	case ${ts_at:-0.0.0.0} in 0.0.0.0 | ::) ts_at=127.0.0.1 ;; esac
	for _ in 1 2 3 4 5 6 7 8 9 10; do
		[ "$(echo | timeout 5 openssl s_client -connect "$ts_at:$ts_web" 2>/dev/null | openssl x509 -noout -fingerprint -sha256 2>/dev/null)" != "$ts_want" ] || return 0
		sleep 1
	done
	return 1
}

action_le() {
	# (le_panel: the panel's address, this run's alone; le_venv has a le_host of its own, the wheelhouse's)
	le_id=$(plan id) le_panel=$(plan panel_host | tr '[:upper:]' '[:lower:]') le_url=$(plan acme_url)
	inst_paths "$le_id"
	le_def=/etc/systemd/system/$in_unit
	[ -f "$le_def" ] || le_def=$in_state/docker
	[ -f "$le_def" ] && [ -f "$in_state/env" ] && [ ! -f "$in_state/unit.saved" ] ||
		run_result failed-cleaned "sqc-$le_id is not installed here" "check again"
	# the owner's own files are the choice until they stop using them (card p3-own-cert)
	[ ! -f "$in_state/cert_from" ] || run_result ok "the panel keeps its own certificate: it is the owner's own" ""
	# a panel bound to loopback is reached through the tunnel alone: no certificate to get for it
	! grep -q -- '--web-bind 127\.0\.0\.1' "$le_def" || run_result ok "the panel keeps its own certificate: the panel listens on 127.0.0.1 only" ""
	# what is certified: an IPv4 address, or a domain name; anything else gets none
	le_as=$(le_kind "$le_panel") || le_keep "no public IPv4 address or domain name to certify" ""
	case $le_as/$le_panel in
	dns/*) ;;
	ip/10.* | ip/127.* | ip/169.254.* | ip/192.168.* | ip/172.1[6-9].* | ip/172.2[0-9].* | ip/172.3[01].* | ip/100.6[4-9].* | ip/100.[7-9][0-9].* | ip/100.1[01][0-9].* | ip/100.12[0-7].*)
		# (a private one only against a directory the plan names: the zoo's Pebble)
		[ -n "$le_url" ] || le_keep "$le_panel is no public address (Let's Encrypt certifies public ones)" "" ;;
	esac
	run_phase prepare 10
	[ -z "$(ss -Hltn 'sport = :80' 2>/dev/null)" ] ||
		le_keep "TCP 80 is taken (Let's Encrypt checks the address there)" "free TCP 80, then get the certificate again"
	le_venv || le_keep "$le_why" "get the certificate again later"
	mkdir -p "$LE_DIR" && chmod 700 "$LE_DIR" && le_hook_text >"$LE_HOOK.new" && chmod 755 "$LE_HOOK.new" && mv -f "$LE_HOOK.new" "$LE_HOOK" ||
		run_result failed-cleaned "cannot write $LE_HOOK" "check the box's disk"
	if [ -n "$(plan acme_ca)" ]; then plan acme_ca | base64 -d >"$LE_DIR/acme-ca.pem" || run_result failed-cleaned "the plan's ACME CA is damaged" "update the app"
	else rm -f "$LE_DIR/acme-ca.pem"; fi
	run_phase issue 40
	# an address: the short-lived profile, the only one Let's Encrypt issues IP certificates on; a name: its default one
	if [ $le_as = dns ]; then
		le_name=dns-$le_panel
		set -- -d "$le_panel"
	else
		le_name=ip-$(printf '%s' "$le_panel" | tr . -)
		set -- --preferred-profile shortlived --ip-address "$le_panel"
	fi
	"$LE_HOOK" open
	# (through the hook, as the renewal: our certbot alone, the directory the plan names trusted through its CA, else Let's
	# Encrypt's own)
	# shellcheck disable=SC2086 # the server's two words when named
	timeout 180 "$LE_HOOK" certbot certonly --standalone --non-interactive --agree-tos --register-unsafely-without-email \
		"$@" --cert-name "$le_name" --keep-until-expiring \
		${le_url:+--server "$le_url"} >"$RUN_DIR/certbot.log" 2>&1
	le_rc=$?
	"$LE_HOOK" close
	[ $le_rc = 0 ] && [ -s "$LE_DIR/live/$le_name/fullchain.pem" ] ||
		le_keep "Let's Encrypt gave none: $(grep -v '^ *$' "$RUN_DIR/certbot.log" | tail -n 3 | tr '\n' ' ' | cut -c1-300)" \
			"get the certificate again later"
	# renewed below 3 days left (a short-lived certificate lives about 6: two days of retries on a 12-hour timer); a name's
	# 90 days are renewed when certbot's own default says so
	[ $le_as = dns ] || grep -q '^renew_before_expiry' "$LE_DIR/renewal/$le_name.conf" 2>/dev/null ||
		sed -i '1i renew_before_expiry = 3 days' "$LE_DIR/renewal/$le_name.conf"
	run_phase install 70
	printf '%s\n' "$le_name" >"$in_state/le.new" && mv -f "$in_state/le.new" "$in_state/le" ||
		run_result failed-cleaned "cannot write $in_state/le" "check the box's disk"
	"$LE_HOOK" deploy "$le_name" || run_result failed-not-rolled-back "the certificate could not be put in place" "get the certificate again"
	printf '[Unit]\nDescription=SanityProtocol csqtt: Let'"'"'s Encrypt renewal (P2 B14)\nAfter=network-online.target\nWants=network-online.target\n\n[Service]\nType=oneshot\nExecStart=%s renew\n' \
		"$LE_HOOK" >/etc/systemd/system/sanity-csqtt-le.service &&
		printf '[Unit]\nDescription=SanityProtocol csqtt: Let'"'"'s Encrypt renewal, twice a day (P2 B14)\n\n[Timer]\nOnCalendar=*-*-* 00,12:00:00\nRandomizedDelaySec=1h\nPersistent=true\n\n[Install]\nWantedBy=timers.target\n' \
			>/etc/systemd/system/sanity-csqtt-le.timer || run_result failed-not-rolled-back "cannot write our renewal timer" "check the box's disk"
	systemctl daemon-reload
	run_cmd systemctl enable --now sanity-csqtt-le.timer ||
		run_result failed-not-rolled-back "our renewal timer would not start" "get the certificate again"
	# the server reloads on SIGUSR1: it serves the lineage's certificate now, or the reload failed
	run_phase verify 90
	tls_serves "$le_def" "$LE_DIR/live/$le_name/fullchain.pem" ||
		run_result failed-not-rolled-back "the server did not take the new certificate (it keeps the one it had)" "«Перезапустить», then read the connection back"
	run_phase "done" 100
	run_result ok "" "read the connection back"
}

# ── repair-box: «Исправить» for B14/B24 and B15 (P2-PLAN §1.3 "Box problems"; P2 B11c) ───────────────────────────────────
# Only the named unit, only while its condition still holds
action_repair_box() {
	rb_code=$(plan code) rb_unit=$(plan unit)
	case "$rb_code $rb_unit" in
	"B14 csqtt-docker-prereq.service" | "B14 csqtt25-docker-prereq.service" | "B24 mrtt-docker-prereq.service")
		# docker.service requires it and its helper is gone, so Docker will not start: the unit goes (an install that put its
		# helper back since is left alone)
		rb_exec=$(systemctl show -p ExecStart --value "$rb_unit" 2>/dev/null | sed -n 's/.*path=\([^ ;]*\).*/\1/p' | head -n 1)
		[ -n "$rb_exec" ] && [ ! -e "$rb_exec" ] || run_result failed-cleaned "$rb_unit has its helper again, or is gone" "check again"
		run_phase repair 50
		: >"$RUN_DIR/switching"
		run_cmd systemctl disable "$rb_unit"
		rm -f "/etc/systemd/system/$rb_unit"
		systemctl daemon-reload
		systemctl reset-failed "$rb_unit" >/dev/null 2>&1
		# Docker, down when the box was inspected, starts again (its containers by their own restart policies) only when the
		# plan says so, as its «Будет» did: it may have been stopped on purpose (B11c review F4)
		rb_docker=''
		if [ "$(plan start_docker)" = 1 ] && systemctl is-enabled --quiet docker.service 2>/dev/null &&
			! systemctl is-active --quiet docker.service; then
			run_cmd systemctl start docker.service || run_result failed-not-rolled-back "docker.service did not start" "read its journal"
			rb_docker='; Docker runs again'
		fi
		run_phase "done" 100
		run_result ok "" "docker.service no longer requires $rb_unit$rb_docker"
		;;
	"B15 csqtt-letsencrypt.timer")
		# swg-panel holds the stock install's port, and the stock certificate timer still runs for a server that will not
		systemctl is-active --quiet csqtt-letsencrypt.timer && ! systemctl is-active --quiet csqtt.service ||
			run_result failed-cleaned "the stock certificate timer no longer runs beside a stopped stock install" "check again"
		run_phase repair 50
		: >"$RUN_DIR/switching"
		run_cmd systemctl disable --now csqtt-letsencrypt.timer
		run_phase "done" 100
		run_result ok "" "the stock certificate timer is off"
		;;
	"S1 /etc/sysctl.d/99-sanity-csqtt.conf")
		# ours, kept for a csqtt server that ran beside our last instance and went its own way since (B11a verify R1): taken by
		# the removal's own rules, which keep it while an instance of ours or a csqtt server is there to need it
		[ -f "$HOST_DROPIN" ] || run_result failed-cleaned "our sysctl drop-in is gone already" "check again"
		run_phase repair 50
		: >"$RUN_DIR/switching"
		host_dropin_drop
		[ ! -f "$HOST_DROPIN" ] || run_result failed-cleaned "an instance of ours, a stock install or a csqtt server beside still needs our sysctl drop-in" "check again"
		run_phase "done" 100
		run_result ok "" "our sysctl drop-in is gone; forwarding stays on until the next boot"
		;;
	*) run_result failed-cleaned "no repair for $rb_code $rb_unit" "update the app" ;;
	esac
}

# ── rebuild-manifest: «Починить» for an instance of ours whose manifest was lost (§1.3; P2 B11c) ──────────────────────────
# From what lives, by the id alone: its two roots and its unit; its openings found by their own names (inst_found_host). A
# server put in the app's folders by hand (P3 plan §0 item 26b, D3; the operator, 2026-12-10: «Tidy it in place») is brought
# into the app's form in place, keeping its id, ports, interface, subnet, slot, store, env, certificate and passwords: its
# folder current made the release the check named (`<version>-<sha8>` of the build it hashed — a removal keeps that name and
# the check reads its version, M-150), its unit given the update line, each step only when needed, and no restart. A
# failure after the first change puts back what it changed
action_rebuild_manifest() {
	rbm_id=$(plan id)
	inst_paths "$rbm_id"
	rbm_unit=/etc/systemd/system/$in_unit
	[ -f "$rbm_unit" ] && [ -d "$in_state" ] || run_result failed-cleaned "sqc-$rbm_id is not installed here" "check again"
	[ ! -f "$in_state/manifest.json" ] || run_result failed-cleaned "sqc-$rbm_id has its manifest" "check again"
	run_phase repair 50
	# (1) a server the app did not make (its id no 6 hex): its unit starts it in the app's own form, the one every later run
	# reads, or nothing changes (inst_form_why); one the app made runs its unit as the app wrote it (the card's review R4)
	case $rbm_id in
	[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) ;;
	*)
		rbm_why=$(inst_form_why "$rbm_id")
		[ -z "$rbm_why" ] || run_result failed-cleaned "the unit of sqc-$rbm_id does not start it as the app's do: $rbm_why" "check again"
		;;
	esac
	# (2) current a release: a folder current moved whole (its other files with it; -T, or into an existing release it would
	# nest) and linked; a box that went down between the two finds the release and links it alone. The server keeps running:
	# its binary's inode does not move (a crash-restart between the two fails once, and the unit's RestartSec takes it)
	rbm_cur=$in_root/current rbm_rel=$(plan release) rbm_did=''
	if [ ! -L "$rbm_cur" ]; then
		case $rbm_rel in '' | .* | *[!0-9a-z.-]*) run_result failed-cleaned "the build of sqc-$rbm_id is not known" "check again" ;; esac
		rbm_to=$in_root/releases/$rbm_rel
		if [ -d "$rbm_cur" ]; then
			mkdir -p "$in_root/releases" && mv -T "$rbm_cur" "$rbm_to" || {
				rmdir "$in_root/releases" 2>/dev/null
				run_result failed-cleaned "cannot turn $rbm_cur into the release $rbm_to" "check the box's disk"
			}
			rbm_did=moved
		elif [ ! -d "$rbm_to/" ]; then
			run_result failed-cleaned "sqc-$rbm_id is not installed here" "check again"
		fi
		ln -s "$rbm_to" "$rbm_cur" || { rbm_undo; run_result failed-cleaned "cannot turn $rbm_cur into the release $rbm_to" "check the box's disk"; }
		rbm_did="$rbm_did linked"
	fi
	# (3) the unit's update line (inst_unit_text's): without it a boot after an update killed mid-way leaves a record the next
	# update reads (B10 verify N1); every other line kept, read again by systemd, the server not restarted
	if ! grep -qF "/run/sanity-csqtt-$rbm_id.updating" "$rbm_unit"; then
		cp -p "$rbm_unit" "$in_state/unit.rebuild" || { rbm_undo; run_result failed-cleaned "cannot write $in_state/unit.rebuild" "check the box's disk"; }
		rbm_line=$(printf "ExecStartPost=-/bin/sh -c '[ -e /run/sanity-csqtt-%s.updating ] || exec rm -f %s/update.pending'" "$rbm_id" "$in_state")
		awk -v add="$rbm_line" '{print} /^ExecStart=/ && !s {print add; s = 1}' "$rbm_unit" >"$rbm_unit.new" &&
			mv -f "$rbm_unit.new" "$rbm_unit" || { rm -f "$rbm_unit.new"; rbm_undo; run_result failed-cleaned "cannot write $rbm_unit" "check the box's disk"; }
		rbm_did="$rbm_did unit"
		systemctl daemon-reload
	fi
	MF=$in_state/manifest.json MF_ID=$rbm_id
	MF_OBJECTS="dir $in_state
dir $in_root
unit $rbm_unit"
	MF_HOST=$(inst_found_host "$rbm_id")
	mf_write || { rm -f "$MF.new"; rbm_undo; run_result failed-cleaned "cannot write $MF" "check the box's disk"; }
	rm -f "$in_state/unit.rebuild"
	# (4) the main password its store keeps alone, an env's set over it at every start (card p3-server-envpass); the server not
	# restarted: it runs on the store's already
	[ -z "$(inst_env_main_out "$in_state" "$in_root/current/csqtt-server")" ] || rbm_did="$rbm_did env"
	run_phase "done" 100
	rbm_said=$(printf '%s\n' "$MF_HOST" | awk 'NF {print $1}' | sort | uniq -c | awk '{printf "%s%s x%s", s, $2, $1; s = ", "}')
	rbm_said=${rbm_said:+: $rbm_said}
	case " $rbm_did " in *" linked "*) rbm_said="$rbm_said; its folder current is the release $rbm_rel" ;; esac
	case " $rbm_did " in *" unit "*) rbm_said="$rbm_said; its unit has the update line" ;; esac
	case " $rbm_did " in *" env "*) rbm_said="$rbm_said; its env no longer sets the main password, which its store keeps" ;; esac
	run_result ok "" "the manifest of sqc-$rbm_id is rebuilt$rbm_said"
}

# The flags the app's own units carry — action_create's cr_flags; HandmadeTest holds the two equal
INST_FLAGS='--listen --web-port --config-dir --instance --iface --tun-addr --instance-slot --web-bind --host-tuning'

# inst_form_why <id> (after inst_paths): nothing when the instance's unit starts its server in the app's own form, else the
# first thing that differs. That form is what every run reads of a server: the unit's one ExecStart= line — the binary of its
# own folder, then the app's flags as `--name value` — and the panel's access in <state>/env alone; the server itself would
# also take settings from other lines, files and drop-ins, which no run reads (P3 plan §0 item 26b, the fix redesign R1: the
# allowed form, where a list of forbidden ones kept missing one). env-judged: a convert's cv_env has read the env already
inst_form_why() {
	fw_id=$1 fw_env=${2:-} fw_u=/etc/systemd/system/$in_unit fw_bin=$in_root/current/csqtt-server
	[ "$(grep -c '^[[:space:]]*ExecStart[[:space:]]*=' "$fw_u")" = 1 ] && grep -q '^ExecStart=' "$fw_u" ||
		{ echo "its unit has not one ExecStart= line"; return 0; }
	fw_exec=$(sed -n 's/^ExecStart=//p' "$fw_u")
	case "$fw_exec " in "$fw_bin "*) ;; *) echo "its binary is not $fw_bin"; return 0 ;; esac
	# the line as the app writes it: each flag the app's, once, its value plain, one space between words — what every run's
	# `--name \(…\)` patterns read (the card's whole-card review R1: blanks, tabs and ${…} were read one way here, another there)
	fw_seen=' ' fw_norm=$fw_bin
	set -f
	# shellcheck disable=SC2086 # the flags, word by word (no globbing: set -f)
	set -- ${fw_exec#"$fw_bin"}
	set +f
	while [ $# -gt 0 ]; do
		case $1 in *=*) echo "its ExecStart= writes ${1%%=*}=… where the app's write it and its value apart"; return 0 ;; esac
		case " $INST_FLAGS " in *" $1 "*) ;; *) echo "its ExecStart= has $1, which the app's units do not carry"; return 0 ;; esac
		case $fw_seen in *" $1="*) echo "its ExecStart= gives $1 twice"; return 0 ;; esac
		case ${2:-} in '' | -* | *[!]A-Za-z0-9._:/[-]*) echo "its ExecStart= gives $1 no plain value"; return 0 ;; esac
		fw_seen="$fw_seen$1=$2 " fw_norm="$fw_norm $1 $2"
		shift 2
	done
	[ "$fw_exec" = "$fw_norm" ] || { echo "its ExecStart= is not one space between its words"; return 0; }
	for fw_f in --listen --web-port --iface; do
		case $fw_seen in *" $fw_f="*) ;; *) echo "its ExecStart= names no $fw_f"; return 0 ;; esac
	done
	case $fw_seen in *" --config-dir=$in_state "*) ;; *) echo "its --config-dir is not $in_state"; return 0 ;; esac
	case $fw_seen in *" --instance=sqc-$fw_id "*) ;; *) echo "its --instance is not sqc-$fw_id"; return 0 ;; esac
	# its settings from <state>/env alone, in lines the runs read as systemd does (inst_env: the first `KEY=`, double quotes
	# alone taken off; the review's R2 R3)
	[ "$(grep -c '^[[:space:]]*EnvironmentFile[[:space:]]*=' "$fw_u")" = 1 ] && grep -qx "EnvironmentFile=$in_state/env" "$fw_u" ||
		{ echo "its EnvironmentFile= is not the app's, EnvironmentFile=$in_state/env"; return 0; }
	! grep -q '^[[:space:]]*Environment[[:space:]]*=' "$fw_u" || { echo "its unit sets Environment="; return 0; }
	[ -f "$in_state/env" ] || { echo "it has no $in_state/env"; return 0; }
	for fw_k in CSQTT_WEB_USER CSQTT_WEB_PASS CSQTT_WEB_SECRET_PATH CSQTT_PUBLIC_IP CSQTT_PANEL_HOST; do
		[ "$fw_env" != env-judged ] || break
		fw_n=$(grep -c "^[[:space:]]*${fw_k}[[:space:]]*=" "$in_state/env")
		[ "$fw_n" -le 1 ] && [ "$fw_n" = "$(grep -c "^$fw_k=" "$in_state/env")" ] &&
			! grep "^$fw_k=" "$in_state/env" | cut -d= -f2- | grep -q "[[:space:]\"'\\\\\$]" ||
			{ echo "its env sets $fw_k in a form the app's env never has"; return 0; }
	done
	# (systemd's own list of the drop-ins it reads for the unit, but the one every service on the box takes: Ubuntu's
	# service.d/10-timeout-abort.conf; P3 plan §0 item 26b, the fix redesign's review, round 9)
	fw_drop=$(systemctl show -p DropInPaths --value "$in_unit" 2>/dev/null | tr ' ' '\n' | grep -v '/service\.d/' | grep -m 1 .)
	[ -z "$fw_drop" ] || { echo "systemd changes its unit through $fw_drop"; return 0; }
	[ ! -L "$fw_bin" ] || echo "its binary in current is a link"
	return 0
}

# what action_rebuild_manifest changed, put back: the unit's copy, then current as it was (a folder moved back, or the link
# alone that a box gone down between the two left to make)
rbm_undo() {
	case " $rbm_did " in *" unit "*)
		mv -f "$in_state/unit.rebuild" "$rbm_unit" && systemctl daemon-reload ;;
	esac
	rm -f "$in_state/unit.rebuild"
	case " $rbm_did " in *" linked "*) rm -f "$rbm_cur" ;; esac
	case " $rbm_did " in *" moved "*) mv -T "$rbm_to" "$rbm_cur" && rmdir "$in_root/releases" 2>/dev/null ;; esac
	return 0
}

# ── swgPanel on the box (card p3-create-swg; CREATE-NEW-PLAN §3.2) ─────────────────────────────────────────────────────────
# Two runs — swg-install (a master or a node, bare-metal or Docker) and swg-uninstall (swgPanel's own uninstaller) — through
# swgPanel's bootstrap.sh, fetched at the plan's channel: panel releases carry no tags, `main` is the release channel and a
# node joins at its panel's (the app API's `ref`). Unattended: no terminal, so every question takes its default
# (bootstrap.sh SWG_TTY); the five that would still stop it are answered here (the method and role as words, -on-conflict
# abort, SWG_OTHER_PANEL=abort) or refused by the app before the run (another swg, a recovery left, NixOS). The password and
# the node token come from the run's secrets into the installer's environment, never a command line (swgPanel's own rule).
# And four quick verbs, no run: swg-code, swg-api (the relay to a panel's local door), fw-open, fw-close.
SWG_RAW=https://raw.githubusercontent.com/SanityProtocol/swg-panel
SWG_PORTS=/var/lib/sanityprotocol/swg-ports
SWG_DOCKER_DIR=/opt/swg-panel-docker

swg_ref_ok() { case $1 in '' | -* | *[!A-Za-z0-9._/-]* | *..*) return 1 ;; esac; }
swg_iface_ok() { case $1 in '' | -* | *[!A-Za-z0-9_-]*) return 1 ;; esac; [ ${#1} -le 15 ]; }
swg_port_ok() { case $1 in '' | *[!0-9]*) return 1 ;; esac; [ "$1" -ge 1 ] && [ "$1" -le 65535 ]; }

# python3 3.8 or newer, which install-host.sh needs and installs nowhere (3.7 for a node; one bar for both): installed when
# missing or older, as host_iptables installs iptables. Never removed.
swg_python() {
	python3 -c 'import sys; sys.exit(sys.version_info < (3, 8))' 2>/dev/null && return 0
	run_safe_point
	run_phase packages 10
	sp_fail() { run_result failed-cleaned "python3 could not be installed" "check the box's package sources, then try again"; }
	if command -v apt-get >/dev/null 2>&1; then
		host_lock_wait || run_result failed-cleaned "the package lock is held by $(apt_lock_holder)" "wait for it to finish, then try again"
		run_beat_start "the package manager"
		run_cmd env DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends python3 </dev/null ||
			{ run_cmd env DEBIAN_FRONTEND=noninteractive apt-get update -q </dev/null &&
				run_cmd env DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends python3 </dev/null; } || sp_fail
	elif command -v dnf >/dev/null 2>&1; then
		run_beat_start "the package manager"
		run_cmd dnf install -y -q python3 </dev/null || sp_fail
	else
		sp_fail
	fi
	run_beat_stop
	python3 -c 'import sys; sys.exit(sys.version_info < (3, 8))' 2>/dev/null ||
		run_result failed-cleaned "this system's python3 is older than 3.8, which swgPanel needs" "use Ubuntu 20.04 or Debian 11 or newer"
}

# bootstrap.sh at the plan's ref, into the run's directory
swg_fetch() {
	run_phase fetch 20
	sf_ref=$(plan ref)
	swg_ref_ok "$sf_ref" || run_result failed-cleaned "bad channel '$sf_ref'" "update the app"
	run_beat_start "github.com"
	if command -v curl >/dev/null 2>&1; then
		run_cmd curl -fsSL --retry 2 --max-time 60 -o "$RUN_DIR/bootstrap.sh" "$SWG_RAW/$sf_ref/bootstrap.sh"
	else
		run_cmd wget -q -t 3 -T 60 -O "$RUN_DIR/bootstrap.sh" "$SWG_RAW/$sf_ref/bootstrap.sh"
	fi || run_result failed-cleaned "swgPanel could not be downloaded from github.com" "check that the server reaches github.com, then try again"
	run_beat_stop
	[ -s "$RUN_DIR/bootstrap.sh" ] || run_result failed-cleaned "swgPanel's bootstrap.sh came empty" "try again"
}

# swgPanel's installer, its output streamed into the log as it comes (a run_cmd keeps it until the end; an install takes
# minutes), colours off, every secret redacted (the secrets read in BEGIN: with an empty first file, `NR == FNR` would take
# every line of the output for a secret); its exit status in $RUN_DIR/rc. Debian's and Ubuntu's awk is mawk, which reads a pipe
# in blocks until its end unless told `-W interactive` (the review's ES2: a whole install's log came at its end, or never).
# It runs in a session of its own, watched while it runs (swg_watch): one that was stopped leaves $RUN_DIR/cut
swg_stream() {
	run_emit STEP "$RUN_STEP" "$(printf '%s\n' "$*" | run_redact)"
	(umask 077 && : >"$RUN_DIR/rc")
	rm -f "$RUN_DIR/cut" "$RUN_DIR/pgid" "$RUN_DIR/stoppable"
	run_up >"$RUN_DIR/heard"
	# there while its output is read: made first and removed at the end, which a full disk cannot refuse
	: >"$RUN_DIR/streaming"
	ss_awk='awk'
	awk -W version 2>/dev/null | grep -q mawk && ss_awk='awk -W interactive'
	# shellcheck disable=SC2086 # $ss_awk is the command and its option, split on purpose
	{ setsid -w /bin/sh -c 'echo $$ >"$0"; exec "$@"' "$RUN_DIR/pgid" "$@" </dev/null 2>&1; echo $? >"$RUN_DIR/rc"; } |
		$ss_awk -v f="$RUN_DIR/secrets" 'BEGIN {while ((getline l < f) > 0) {i = index(l, "="); if (i && length(l) > i) s[++n] = substr(l, i + 1)}}
			{gsub(/\033\[[0-9;]*[A-Za-z]/, ""); gsub(/\r/, "")
			 for (k = 1; k <= n; k++) {while ((p = index($0, s[k])) > 0) $0 = substr($0, 1, p - 1) "***" substr($0, p + length(s[k]))}
			 print; fflush()}' |
		{ while IFS= read -r ss_l || [ -n "$ss_l" ]; do csqtt_emit OUT "$ss_l" >>"$RUN_LOG"; run_up >"$RUN_DIR/heard"; done
			rm -f "$RUN_DIR/streaming"; } &
	swg_watch
	ss_rc=$(cat "$RUN_DIR/rc" 2>/dev/null)
	rm -f "$RUN_DIR/rc" "$RUN_DIR/heard" "$RUN_DIR/pgid" "$RUN_DIR/stoppable"
	return "${ss_rc:-1}"
}

# A silent installer (2.6.1 item 31: a user's install stood at 30 % for an hour, with no way out). Nothing here tells a hung
# installer from a slow one but the time it writes nothing, so nothing is stopped by itself: after SWG_QUIET_ASK seconds the
# user may stop it (the operator, 2026-12-23). Never while a package manager works, whose lock says so.
SWG_QUIET_ASK=600

# seconds since the box started (the wall clock of a new VPS may jump)
run_up() {
	read -r ru_s _ </proc/uptime
	echo "${ru_s%%.*}"
}

# seconds since the program's last line, or since a package manager last worked
swg_quiet() {
	sq_at=$(cat "$RUN_DIR/heard" 2>/dev/null)
	# (none yet, or a line is being noted this moment: not silent)
	[ -n "$sq_at" ] || { echo 0; return 0; }
	echo $(($(run_up) - sq_at))
}

# until the program's output has ended; stops it when the user asked while they might (cmd_cancel takes that only once
# $RUN_DIR/stoppable is there; a line that comes after it does not undo it)
swg_watch() {
	sw_i=0
	while [ -e "$RUN_DIR/streaming" ]; do
		sleep 1
		sw_i=$((sw_i + 1))
		[ $((sw_i % 5)) = 0 ] || continue
		sw_asked=''
		[ ! -e "$RUN_DIR/cancel" ] || [ ! -e "$RUN_DIR/stoppable" ] || sw_asked=1
		if [ -n "$(apt_lock_holder)" ]; then
			run_up >"$RUN_DIR/heard"
			[ -n "$sw_asked" ] || rm -f "$RUN_DIR/stoppable"
		elif [ -n "$sw_asked" ]; then
			# (one that ended by itself this second is not one that was stopped)
			[ ! -e "$RUN_DIR/streaming" ] || swg_cut
			return 0
		elif [ "$(swg_quiet)" -ge "$SWG_QUIET_ASK" ]; then
			# (a cancel left from before the offer is not taken now)
			[ -e "$RUN_DIR/stoppable" ] || { rm -f "$RUN_DIR/cancel"; : >"$RUN_DIR/stoppable"; }
		else rm -f "$RUN_DIR/stoppable"; fi
	done
}

# the program and all it started, told to end, then made to; what of its output is still on its way gets a moment
swg_cut() {
	: >"$RUN_DIR/cut"
	sc_g=$(cat "$RUN_DIR/pgid" 2>/dev/null)
	[ -n "$sc_g" ] || return 0
	kill -s TERM -- "-$sc_g" 2>/dev/null
	sc_i=0
	while kill -s 0 -- "-$sc_g" 2>/dev/null && [ $sc_i -lt 20 ]; do sleep 1; sc_i=$((sc_i + 1)); done
	kill -s KILL -- "-$sc_g" 2>/dev/null
	sc_i=0
	while [ -e "$RUN_DIR/streaming" ] && [ $sc_i -lt 10 ]; do sleep 1; sc_i=$((sc_i + 1)); done
	return 0
}

# root's own home for swgPanel's scripts: the run's transient unit has no HOME, and acme.sh, which a master's installer sets
# up for Let's Encrypt, then lands in /.acme.sh and is not found there (alb-onyx, 2026-12-16: «acme.sh not found after install»)
swg_home() {
	HOME=$(getent passwd root 2>/dev/null | cut -d: -f6)
	[ -n "$HOME" ] || HOME=/root
	export HOME
}

# swg-install: role=master|node, method=bare|docker, ref; a master's domain, port, user, tls, node_name, endpoint and its
# secret `pass`; a node's panel_url, node_name, endpoint, verify, fp and its secret `token`. The result is the installer's own
# (SWG_RESULT_FILE, written after exit 0 or 3): 3 = installed and not working. Nothing is removed on a failure: the installers
# re-install in place, so «Повторить» finishes the job (CREATE-NEW-PLAN §3.2).
action_swg_install() {
	si_role=$(plan role) si_method=$(plan method)
	case $si_role:$si_method in master:bare | master:docker | node:bare | node:docker) ;;
	*) run_result failed-cleaned "bad plan: $si_role on $si_method" "update the app" ;;
	esac
	swg_python
	run_safe_point
	swg_fetch
	# the last point a cancel is taken at: the installers are not stopped half-way (a package manager cut off is §6.8's case),
	# so from here a cancel is refused, never taken and then ignored (the review's ES3)
	run_safe_point
	: >"$RUN_DIR/switching"
	run_phase "swg install" 30
	si_res=$RUN_DIR/swg-result.json
	rm -f "$si_res"
	si_word=$si_method
	[ "$si_method" = docker ] || si_word=bare-metal
	si_sec() { sed -n "s/^$1=//p" "$RUN_DIR/secrets" | head -n 1; }
	swg_home
	# exported into this run's own shell, which only the installer inherits: no value on any command line
	SWG_RESULT_FILE=$si_res SWG_REF=$(plan ref) SWG_ON_CONFLICT=abort SWG_OTHER_PANEL=abort
	export SWG_RESULT_FILE SWG_REF SWG_ON_CONFLICT SWG_OTHER_PANEL
	if [ "$si_role" = master ]; then
		if [ "$si_method" = docker ]; then
			ROLE=master PANEL_DOMAIN=$(plan domain) PANEL_PORT=$(plan port) TLS=$(plan tls) PANEL_USER=$(plan user) \
				PANEL_PASSWORD=$(si_sec pass) NODE_NAME=$(plan node_name) NODE_ENDPOINT=$(plan endpoint)
			export ROLE PANEL_DOMAIN PANEL_PORT TLS PANEL_USER PANEL_PASSWORD NODE_NAME NODE_ENDPOINT
		else
			ROLE=master PANEL_DOMAIN=$(plan domain) PORT=$(plan port) TLS_MODE=$(plan tls) BASIC_USER=$(plan user) \
				BASIC_PASS=$(si_sec pass) HOST_NODE_NAME=$(plan node_name) HOST_ENDPOINT_IP=$(plan endpoint)
			export ROLE PANEL_DOMAIN PORT TLS_MODE BASIC_USER BASIC_PASS HOST_NODE_NAME HOST_ENDPOINT_IP
		fi
	else
		PANEL_URL=$(plan panel_url) NODE_TOKEN=$(si_sec token) NODE_NAME=$(plan node_name) \
			ENDPOINT_IP=$(plan endpoint) NODE_ENDPOINT=$(plan endpoint) TLS_VERIFY=$(plan verify) TLS_FINGERPRINT=$(plan fp)
		export PANEL_URL NODE_TOKEN NODE_NAME ENDPOINT_IP NODE_ENDPOINT TLS_VERIFY TLS_FINGERPRINT
	fi
	run_beat_start "the swgPanel installer"
	si_rc=0
	swg_stream bash "$RUN_DIR/bootstrap.sh" "$si_word" "$si_role" -on-conflict abort || si_rc=$?
	run_beat_stop
	rm -f "$RUN_DIR/bootstrap.sh"
	[ ! -e "$RUN_DIR/cut" ] || run_result failed-not-rolled-back "swgPanel's installer was stopped as asked" "try again: the installer finishes what it began"
	# the status says it all (swgPanel's W1): 0 = the panel answers and the node's first sync went through, 3 = installed and
	# not working (its reason from the result file); the file holds no more the app needs (it set the login itself). A failure
	# is said at the step it happened in.
	case $si_rc in
	0 | 3) ;;
	*) run_result failed-not-rolled-back "swgPanel's installer stopped (status $si_rc)" "try again: the installer finishes what it began" ;;
	esac
	# a real install that reached its end leaves its verdict (swgPanel's lib/common.sh: «no file means no verdict»): a 0 with
	# none is an installer that stopped before installing, such as one that met another method's swgPanel (the review's ES6)
	[ -s "$si_res" ] || run_result failed-not-rolled-back "swgPanel's installer ended with no verdict (status $si_rc)" "try again"
	# a Docker master's password: install-docker.sh puts a placeholder in the .env and re-creates the panel without it, but
	# compose prefers this run's exported value to the .env's, so the container would keep it (the review's ES1); once more
	# without it, which is nothing when the .env still holds it
	if [ "$si_role:$si_method" = master:docker ]; then
		unset PANEL_PASSWORD
		if docker compose version >/dev/null 2>&1; then
			(cd "$SWG_DOCKER_DIR" && run_cmd docker compose --profile master up -d swg-panel) || true
		elif command -v docker-compose >/dev/null 2>&1; then
			(cd "$SWG_DOCKER_DIR" && run_cmd docker-compose --profile master up -d swg-panel) || true
		fi
		# a re-made panel answers its local door again before the result: the app checks it from outside and pairs at once
		# (the verify's V-es-3; install-docker.sh waits on the same /healthz)
		si_door=$(swg_door) si_i=0
		[ "$si_rc" = 0 ] || si_door=''   # installed and not working: nothing asks the door next (V2-7)
		while [ -n "$si_door" ] && [ "$si_i" -lt 60 ]; do
			python3 -c 'import sys, urllib.request
urllib.request.build_opener(urllib.request.ProxyHandler({})).open("http://127.0.0.1:%s/healthz" % sys.argv[1], timeout=2)' "$si_door" 2>/dev/null && break
			si_i=$((si_i + 1))
			sleep 1
		done
	fi
	run_phase result 95
	[ "$si_rc" = 0 ] && run_result ok "" ""
	run_result installed-not-working "$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1])).get("why") or "")' "$si_res" 2>/dev/null)" \
		"check again in a minute"
}

# swg-uninstall: swgPanel's own uninstaller, every swg component (`--yes`; one swg never made — another's WireGuard
# interface — is kept: never decided unattended). keep_data=1 keeps the panel's data (its users, peers and nodes) and the
# Docker data for a later install; csqtt and WDTT servers' stores go with them. Then the UDP ports the app opened for
# servers on this node. The run says ok only when no swg unit and no swg container is left.
action_swg_uninstall() {
	su_keep=$(plan keep_data)
	su_del=yes
	[ "$su_keep" = 1 ] && su_del=no
	# its ref is the release channel: the uninstaller of a release removes what any release installed
	swg_fetch
	run_safe_point
	: >"$RUN_DIR/switching"
	run_phase uninstall 40
	run_beat_start "the swgPanel uninstaller"
	su_rc=0
	swg_home
	export PANEL_DATA_DEL=$su_del DOCKER_DATA_DEL=$su_del DOCKER_KEEP_CONFS=no CSQTT_DATA_DEL=yes WDTT_DATA_DEL=yes \
		ARCHIVES_DEL=$su_del RESTORE_CTRS=yes REMOVE_DOCKER_IMAGES=yes
	swg_stream bash "$RUN_DIR/bootstrap.sh" uninstall --yes || su_rc=$?
	run_beat_stop
	rm -f "$RUN_DIR/bootstrap.sh"
	[ ! -e "$RUN_DIR/cut" ] || run_result failed-not-rolled-back "swgPanel's uninstaller was stopped as asked" "try again"
	run_phase result 95
	su_left=''
	for su_u in swg-panel-server swg-noded; do
		[ -f "/etc/systemd/system/$su_u.service" ] && su_left="$su_left $su_u.service"
	done
	if command -v docker >/dev/null 2>&1; then
		for su_c in swg-panel swg-node swg-sub; do
			docker inspect "$su_c" >/dev/null 2>&1 && su_left="$su_left $su_c"
		done
	fi
	[ -z "$su_left" ] || run_result failed-not-rolled-back "still on the box:$su_left (the uninstaller's status $su_rc)" "try again"
	# the ports only after every server went: a failed removal leaves running servers reachable (the review's ES10)
	run_phase ports 98
	swg_ports_close ''
	run_result ok "" ""
}

# the local door of a panel on this box: a bare master's LOCAL_PORT, a Docker panel's PANEL_LOCAL_PORT (8088 unset)
swg_door() {  # (a .env's line may carry a trailing comment: swgPanel's bootstrap reads it the same way)
	sd_p=$(sed -n 's/^LOCAL_PORT=//p' /etc/swg-panel/install.conf 2>/dev/null | head -n 1 | sed 's/[[:space:]]\{1,\}#.*$//' | tr -d '"'\'' ')
	if [ -z "$sd_p" ] || [ "$sd_p" = 0 ]; then
		sd_p=''
		[ -f "$SWG_DOCKER_DIR/.env" ] && sd_p=$(sed -n 's/^PANEL_LOCAL_PORT=//p' "$SWG_DOCKER_DIR/.env" | head -n 1 | sed 's/[[:space:]]\{1,\}#.*$//' | tr -d '"'\'' ')
		[ -f "$SWG_DOCKER_DIR/.env" ] && [ -z "$sd_p" ] && sd_p=8088
	fi
	swg_port_ok "$sd_p" && echo "$sd_p"
}

# swg-code: a one-time code from the panel on this box (its own swg-app-code), for the app's pairing
cmd_swg_code() {
	sc_rc=0
	if [ -x /usr/local/bin/swg-app-code ]; then
		sc_out=$(/usr/local/bin/swg-app-code 2>&1) || sc_rc=$?
	elif command -v docker >/dev/null 2>&1 && docker inspect swg-panel >/dev/null 2>&1; then
		sc_out=$(docker exec swg-panel swg-app-code 2>&1) || sc_rc=$?
	else
		csqtt_emit SWG error "no swgPanel on this box"
		csqtt_end
		exit 1
	fi
	sc_code=$(printf '%s\n' "$sc_out" | grep -o 'swga1_[A-Za-z0-9_=-]*' | head -n 1)
	if [ $sc_rc = 0 ] && [ -n "$sc_code" ]; then
		csqtt_emit SWG code "$sc_code"
	else
		csqtt_emit SWG error "$(printf '%s\n' "$sc_out" | tail -n 3 | tr '\n' ' ')"
	fi
	csqtt_end
}

# swg-api: one call of the app API at the panel's local door (plain HTTP on this box's loopback, which the phone does not
# speak), for the engine alone. Its input is $SWG_API_IN, base64 of: the token, the method, the path under /api/app/v1/, then
# the body — set by the engine in the script's own text, which reaches the box as the script does (stdin, or a private file
# behind a sudo password), so the token is on no command line. Out: the status and the body (base64), never a log.
cmd_swg_api() {
	sa_port=$(swg_door)
	[ -n "$sa_port" ] || { csqtt_emit SWG error "no panel door on this box"; csqtt_end; exit 1; }
	if command -v python3 >/dev/null 2>&1; then
		printf '%s' "${SWG_API_IN:-}" | base64 -d 2>/dev/null | python3 -c 'import base64, sys, urllib.error, urllib.request
tok = sys.stdin.readline().strip(); meth = sys.stdin.readline().strip(); path = sys.stdin.readline().strip(); body = sys.stdin.read()
ok = meth in ("GET", "POST") and path and all(c.isalnum() or c in "/._-?=&" for c in path) and ".." not in path
if not ok:
    print("CSQTT_SWG|error|bad request"); print("CSQTT_END|1"); sys.exit(2)
req = urllib.request.Request("http://127.0.0.1:%s/api/app/v1/%s" % (sys.argv[1], path), method=meth,
                             data=body.encode() if meth == "POST" else None,
                             headers={"Content-Type": "application/json", "User-Agent": "csqtt-app"})
if tok: req.add_header("Authorization", "Bearer " + tok)
try:
    r = urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=20); code, data = r.status, r.read()
except urllib.error.HTTPError as e:
    code, data = e.code, e.read()
except Exception as e:
    print("CSQTT_SWG|error|" + str(e).replace("|", "/").replace("\n", " ")[:200]); print("CSQTT_END|1"); sys.exit(1)
print("CSQTT_SWG|http|%d" % code); print("CSQTT_SWG|body|" + base64.b64encode(data[:262144]).decode()); print("CSQTT_END|2")' "$sa_port"
		exit $?
	fi
	csqtt_emit SWG error "python3 is not installed"
	csqtt_end
	exit 1
}

# fw-open <iface> <port>: the UDP port of a csqtt server on this node, opened where a firewall would drop it (W4 moved to the
# app): ufw or firewalld; an iptables box answers `manual` (no rule of ours would outlive a reboot there). A port already open
# is left as it is and not recorded, so fw-close never closes what the app did not open.
cmd_fw_open() {
	swg_iface_ok "$1" && swg_port_ok "$2" || { csqtt_emit SWG error "bad server or port"; csqtt_end; exit 2; }
	fo_fw=$(host_fw_mode) fo_zone=-
	case $fo_fw in
	ufw)
		if ! host_ufw_open "$2/udp"; then
			ufw allow "$2/udp" comment "csqtt-app $1" >/dev/null 2>&1 || { csqtt_emit SWG error "ufw would not open $2/udp"; csqtt_end; exit 1; }
			swg_ports_add "$1" "$2" ufw -
		fi
		;;
	firewalld)
		fo_zone=$(firewall-cmd --get-default-zone 2>/dev/null)
		if ! firewall-cmd -q --permanent --zone="$fo_zone" --query-port="$2/udp" 2>/dev/null; then
			# permanent and live, with no reload: a reload drops firewalld's runtime-only rules (fail2ban's bans)
			firewall-cmd -q --permanent --zone="$fo_zone" --add-port="$2/udp" 2>/dev/null &&
				firewall-cmd -q --zone="$fo_zone" --add-port="$2/udp" 2>/dev/null ||
				{ csqtt_emit SWG error "firewalld would not open $2/udp"; csqtt_end; exit 1; }
			swg_ports_add "$1" "$2" firewalld "$fo_zone"
		fi
		;;
	iptables) fo_fw=manual ;;
	esac
	csqtt_emit SWG fw "$fo_fw"
	csqtt_end
}

swg_ports_add() {  # swg_ports_add <iface> <port> <fw> <zone>
	mkdir -p /var/lib/sanityprotocol && (umask 077 && touch "$SWG_PORTS")
	grep -q "^$1 $2 " "$SWG_PORTS" 2>/dev/null || printf '%s %s %s %s\n' "$1" "$2" "$3" "$4" >>"$SWG_PORTS"
}

# closes the ports the app opened for <iface> ('' = every one), and forgets them
swg_ports_close() {
	[ -f "$SWG_PORTS" ] || return 0
	(umask 077 && : >"$SWG_PORTS.new")
	while read -r spc_if spc_port spc_fw spc_zone; do
		[ -n "$spc_port" ] || continue
		if [ -n "$1" ] && [ "$spc_if" != "$1" ]; then
			printf '%s %s %s %s\n' "$spc_if" "$spc_port" "$spc_fw" "$spc_zone" >>"$SWG_PORTS.new"
			continue
		fi
		case $spc_fw in
		ufw) ufw delete allow "$spc_port/udp" >/dev/null 2>&1 ;;
		firewalld)
			firewall-cmd -q --permanent --zone="$spc_zone" --remove-port="$spc_port/udp" 2>/dev/null
			firewall-cmd -q --zone="$spc_zone" --remove-port="$spc_port/udp" 2>/dev/null
			;;
		esac
	done <"$SWG_PORTS"
	if [ -s "$SWG_PORTS.new" ]; then mv -f "$SWG_PORTS.new" "$SWG_PORTS"; else rm -f "$SWG_PORTS.new" "$SWG_PORTS"; fi
}

# fw-close <iface>…: the ports the app opened for those servers, closed and forgotten (a check found them gone from the node)
cmd_fw_close() {
	for fc_if in "$@"; do
		swg_iface_ok "$fc_if" && swg_ports_close "$fc_if"
	done
	csqtt_emit SWG fw closed
	csqtt_end
}

# journal <instance id> [lines]: «Журнал», the unit's last lines, for the engine alone (root, stdout), each redacted against
# nothing secret it could print (ours print no password: it never generates one)
cmd_journal() {
	inst_id_ok "$1" || { csqtt_emit JOURNAL "bad instance id"; csqtt_end; exit 2; }
	jn_n=${2:-200}
	case $jn_n in '' | *[!0-9]*) jn_n=200 ;; esac
	if [ -f "/var/lib/sanityprotocol/csqtt/$1/docker" ]; then
		# a Docker instance's: its container's log (P2 B13a)
		jn_out=$(docker logs -t --tail "$jn_n" "$(sed -n 's/^# docker //p' "/var/lib/sanityprotocol/csqtt/$1/docker")" 2>&1)
	else
		jn_out=$(journalctl -u "sanity-csqtt-$1.service" -n "$jn_n" -o short-iso --no-pager 2>/dev/null)
	fi
	while IFS= read -r jn_l; do
		[ -z "$jn_l" ] || csqtt_emit JOURNAL "$jn_l"
	done <<EOF
$jn_out
EOF
	csqtt_end
}

# title <instance id> <encoded name, or ->: «Переименовать». One small file: nothing is restarted, and the server need not run
cmd_title() {
	tt_state=/var/lib/sanityprotocol/csqtt/$1 tt_name=$2
	[ "$tt_name" != - ] || tt_name=''
	if ! inst_id_ok "$1" || ! title_ok "$tt_name"; then csqtt_emit TITLE error "bad instance id or title"
	elif [ ! -d "$tt_state" ]; then csqtt_emit TITLE error "sqc-$1 is not installed"
	elif title_put "$tt_state" "$tt_name" 2>/dev/null; then csqtt_emit TITLE ok
	else csqtt_emit TITLE error "cannot write $tt_state/title"; fi
	csqtt_end
}

# cert-check <instance id> <chain> <key> <panel address>: whether the panel of a server that runs could use the pair; nothing is
# written (card p3-own-cert). The paths come in base64: whatever they hold, no shell between reads it
cmd_cert_check() {
	cc_bin=/opt/sanityprotocol/csqtt/$1/current/csqtt-server
	if ! inst_id_ok "$1" || [ ! -x "$cc_bin" ]; then csqtt_emit CERT error "sqc-$1 is not installed"
	elif ! cert_judge "$cc_bin" "$(printf '%s' "$2" | base64 -d)" "$(printf '%s' "$3" | base64 -d)" "$4"; then csqtt_emit CERT error "the server said nothing"
	elif [ -n "$cj_why" ]; then csqtt_emit CERT refused "${cj_why%%: *}" "${cj_why#*: }"
	else csqtt_emit CERT good "$cj_until" "$cj_note"; fi
	csqtt_end
}

# readback <instance id>: the connection to an instance of ours, for the engine alone (stdout; never a log): the ports and
# the panel's bind from its unit, the panel's login and the two addresses (what clients dial, what the panel is opened at:
# empty in an instance made before it had one) from its env, the main password from a copy of its store read by its
# own binary (the panel may have changed it), and the sha256 of the panel's certificate (DER) for the app's pin.
cmd_readback() {
	rb_id=$1
	inst_id_ok "$rb_id" || { csqtt_emit RB error "bad instance id"; csqtt_end; exit 2; }
	rb_state=/var/lib/sanityprotocol/csqtt/$rb_id rb_unit=/etc/systemd/system/sanity-csqtt-$rb_id.service
	# (a Docker instance's flags are its docker file's ExecStart= line, as a unit's: P2 B13a)
	[ -f "$rb_unit" ] || [ ! -f "$rb_state/docker" ] || rb_unit=$rb_state/docker
	rb_bin=/opt/sanityprotocol/csqtt/$rb_id/current/csqtt-server
	if [ ! -f "$rb_unit" ] || [ ! -x "$rb_bin" ] || [ ! -f "$rb_state/env" ]; then
		csqtt_emit RB error "sqc-$rb_id is not installed"
		csqtt_end
		exit 1
	fi
	rb_exec=$(sed -n 's/^ExecStart=//p' "$rb_unit" | head -n 1)
	rb_env() { inst_env "$rb_state" "$1"; }
	csqtt_emit RB public_ip "$(rb_env CSQTT_PUBLIC_IP)"
	csqtt_emit RB panel_host "$(rb_env CSQTT_PANEL_HOST)"
	csqtt_emit RB udp_port "$(printf '%s\n' "$rb_exec" | sed -n 's/.*--listen [^ ]*:\([0-9]*\).*/\1/p')"
	csqtt_emit RB web_port "$(printf '%s\n' "$rb_exec" | sed -n 's/.*--web-port \([0-9]*\).*/\1/p')"
	csqtt_emit RB web_bind "$(printf '%s\n' "$rb_exec" | sed -n 's/.*--web-bind \([^ ]*\).*/\1/p')"
	csqtt_emit RB web_user "$(rb_env CSQTT_WEB_USER)"
	csqtt_emit RB web_pass "$(rb_env CSQTT_WEB_PASS)"
	csqtt_emit RB secret_path "$(rb_env CSQTT_WEB_SECRET_PATH)"
	rb_cert=$(awk '/-----BEGIN CERTIFICATE-----/ {f = 1; next} /-----END CERTIFICATE-----/ {exit} f' "$rb_state/web_cert.pem" 2>/dev/null |
		tr -d '\r' | base64 -d 2>/dev/null | sha256sum | cut -d' ' -f1)
	[ "$rb_cert" = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855 ] && rb_cert=
	csqtt_emit RB cert_sha256 "$rb_cert"
	# who issued it and until when (P2 B14: Let's Encrypt's, renewed by our timer, or the server's own), the lineage it follows
	if command -v openssl >/dev/null 2>&1 && [ -n "$rb_cert" ]; then
		csqtt_emit RB cert_issuer "$(openssl x509 -noout -issuer -nameopt RFC2253 -in "$rb_state/web_cert.pem" 2>/dev/null | sed 's/^issuer=//')"
		csqtt_emit RB cert_not_after "$(openssl x509 -noout -enddate -in "$rb_state/web_cert.pem" 2>/dev/null | sed 's/^notAfter=//')"
	fi
	csqtt_emit RB cert_le "$(cat "$rb_state/le" 2>/dev/null)"
	# the owner's own files, and why the newest of them was not taken (card p3-own-cert)
	csqtt_emit RB cert_from "$(sed -n 1p "$rb_state/cert_from" 2>/dev/null)"
	csqtt_emit RB cert_key "$(sed -n 2p "$rb_state/cert_from" 2>/dev/null)"
	csqtt_emit RB cert_why "$(cat "$rb_state/cert_why" 2>/dev/null)"
	if [ -f "$rb_state/cert_from" ] && cert_judge "$rb_bin" "$rb_state/web_cert.pem" "$rb_state/web_key.pem" ''; then
		csqtt_emit RB cert_names "$cj_names"
		csqtt_emit RB cert_until "$cj_until"
		csqtt_emit RB cert_over "${cj_why#*: }"
	fi
	csqtt_emit RB title "$(head -n 1 "$rb_state/title" 2>/dev/null | tr -cd 'A-Za-z0-9_-' | cut -c1-400)"
	# (the server's line is escaped already; a copy that could not be made reads as a store that could not be read)
	rb_store=$(inst_store_read "$rb_state" "$rb_bin")
	rb_main=$(printf '%s\n' "$rb_store" | grep '^CSQTT_RB|main_password|' | head -n 1)
	if [ -n "$rb_main" ]; then
		printf '%s\n' "$rb_main"
		csqtt_marker_count=$((csqtt_marker_count + 1))
	else
		csqtt_emit RB error "the main password could not be read from the store"
	fi
	# «Звонки VK» of the server (own | hashes): a binary older than the setting prints none, and the app takes the default
	rb_calls=$(printf '%s\n' "$rb_store" | grep '^CSQTT_RB|vk_calls|' | head -n 1)
	if [ -n "$rb_calls" ]; then
		printf '%s\n' "$rb_calls"
		csqtt_marker_count=$((csqtt_marker_count + 1))
	fi
	# card p3-dion: the server's main call provider (vk | dion), the same way: an older binary prints none
	rb_prov=$(printf '%s\n' "$rb_store" | grep '^CSQTT_RB|prov|' | head -n 1)
	if [ -n "$rb_prov" ]; then
		printf '%s\n' "$rb_prov"
		csqtt_marker_count=$((csqtt_marker_count + 1))
	fi
	csqtt_end
}

# names <name>…: what the box's own resolver gives for each name (every address, both families), and the box's own global
# addresses, for the engine alone (the login user; nothing changes): the check of «Адрес подключения» and «Адрес панели»
# before «Создать новый» (CREATE-NEW-PLAN §1.3). Facts only: whether a name leads here is the engine's to say. Each lookup is
# bounded as the inspection's (one try of 2 s per nameserver, 8 s in all)
cmd_names() {
	nm_bound() { if command -v timeout >/dev/null 2>&1; then timeout 8 "$@"; else "$@"; fi; }
	nm_have=0
	command -v getent >/dev/null 2>&1 && nm_have=1
	csqtt_emit BOX "getent=$nm_have" "addrs=$(ip -o addr show scope global 2>/dev/null | awk '{sub(/\/.*/, "", $4); printf "%s%s", s, $4; s = ","}')"
	for nm_n in "$@"; do
		case $nm_n in '' | -* | *[!A-Za-z0-9.-]*) continue ;; esac
		nm_a=''
		[ $nm_have = 0 ] || nm_a=$(nm_bound env RES_OPTIONS='timeout:2 attempts:1' getent ahosts "$nm_n" 2>/dev/null |
			awk '!seen[$1]++ {printf "%s%s", s, $1; s = ","}')
		csqtt_emit NAME "name=$nm_n" "addrs=$nm_a"
	done
	csqtt_end
}

cmd_exec() {
	RUN_ID=$1
	RUN_DIR=$(run_dir "$RUN_ID")
	RUN_LOG=$RUN_DIR/log
	# (an update's marker in /run goes with the run too: UP_MARK, set by action_update)
	trap 'run_beat_stop; rm -f "$RUN_DIR/secrets" "$RUN_DIR/out" ${UP_MARK:+"$UP_MARK"}' EXIT
	run_emit RUN "$RUN_ID" "$(plan action)"
	# a convert cut off before is settled first, whatever this run is for
	ex_cut=$(sed -n 's/.* settle \([a-z0-9-]*\).*/\1/p' "$CV_GUARD" 2>/dev/null)
	[ -z "$ex_cut" ] || sh "$RUN_DIR/run.sh" settle "$ex_cut"
	run_recheck
	# a server whose create was cut off and which came up by itself: any other work on it is the owner's word that it is fine, and
	# the copy it was made from is needed no more (card p3-backup)
	[ "$(plan action)" = create ] || ! inst_id_ok "$(plan id)" ||
		rm -f "/var/lib/sanityprotocol/csqtt/$(plan id)/restore-in" "/var/lib/sanityprotocol/csqtt/$(plan id)/restore-key"
	case $(plan action) in
	selftest) action_selftest ;;
	create) action_create ;;
	update) action_update ;;
	remove) action_remove ;;
	restore) action_restore ;;
	restart) action_restart ;;
	convert) action_convert ;;
	remove-foreign) action_remove_foreign ;;
	repair-box) action_repair_box ;;
	le) action_le ;;
	cert) action_cert ;;
	rebuild-manifest) action_rebuild_manifest ;;
	swg-install) action_swg_install ;;
	swg-uninstall) action_swg_uninstall ;;
	*) run_result failed-cleaned "unknown action $(plan action)" "update the app" ;;
	esac
}

case ${1:-} in
start) cmd_start "${2:?run id}" "${3:?upload dir}" ;;
tail) cmd_tail "${2:?run id}" "${3:-0}" ;;
cancel) cmd_cancel "${2:?run id}" ;;
status) cmd_status ;;
exec) cmd_exec "${2:?run id}" ;;
settle) cmd_settle "${2:?run id}" ;;
readback) cmd_readback "${2:?instance id}" ;;
journal) cmd_journal "${2:?instance id}" "${3:-200}" ;;
names) shift; cmd_names "$@" ;;
cert-check) cmd_cert_check "${2:?instance id}" "${3:?chain}" "${4:?key}" "${5:?address}" ;;
title) cmd_title "${2:?instance id}" "${3:?title}" ;;
swg-code) cmd_swg_code ;;
swg-api) cmd_swg_api ;;
fw-open) cmd_fw_open "${2:-}" "${3:-}" ;;
fw-close) shift; cmd_fw_close "$@" ;;
*) csqtt_emit RUN error "unknown verb: ${1:-}"; csqtt_end; exit 2 ;;
esac
