#include "load.h"

#include <arpa/inet.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

enum {
    PACKET = 1280,
    SEGMENT = PACKET - 40,
    BATCH = 64,
    HOLES = 16,
    WINDOW = 256 * 1024,
    UNREAD_WINDOW = 128 * 1024,
    FLIGHT = 128 * 1024,
    SCALE = 3,
    FIRST_PORT = 20000,
    PORTS = 40000,
};

#define OPEN_WAIT 20.0
#define SEND_AGAIN 0.4

enum { FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16 };
enum { IDLE, OPENING, OPEN, OVER };

typedef struct {
    uint32_t from, to;
} span;

typedef struct {
    int state, kind;
    bool counted, peer_ended, again, unknown;
    uint16_t port;
    uint32_t first, una, next, top;  // what we sent: its start, the first byte not confirmed, the next one, the highest sent
    uint32_t peer_first, got;        // what came: its start, and the first byte missing
    uint32_t peer_window, segment;
    uint32_t flight, calm, mend;  // how much may be under way, where its growth slows, and the end of the loss being mended
    bool mending;
    int peer_scale, due, repeats;
    bool peer_fin_known;
    uint32_t peer_fin;
    span held[HOLES];  // past a hole; the bytes themselves are not kept
    int holes;
    char words[24];
    uint32_t words_length;
    uint64_t out_length, in_length;
    double began, sent_at, heard_at;
} connection;

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t work = PTHREAD_COND_INITIALIZER;
static connection all[LOAD_MOST];
static uint8_t out[BATCH][PACKET];
static csqtt_packet batch[BATCH];
static size_t batched;
static int used;
static uint32_t here, there;
static uint16_t there_port, next_port, number;
static unsigned seed;
static load_result tally;
static double began, ended;
static bool sending, started;

static double now(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec + (double)t.tv_nsec / 1e9;
}

static bool before(uint32_t a, uint32_t b) { return (int32_t)(a - b) < 0; }

static uint32_t get32(const uint8_t *p) { return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3]; }
static uint16_t get16(const uint8_t *p) { return (uint16_t)(p[0] << 8 | p[1]); }
static void put32(uint8_t *p, uint32_t v) { p[0] = (uint8_t)(v >> 24), p[1] = (uint8_t)(v >> 16), p[2] = (uint8_t)(v >> 8), p[3] = (uint8_t)v; }
static void put16(uint8_t *p, uint32_t v) { p[0] = (uint8_t)(v >> 8), p[1] = (uint8_t)v; }

static uint32_t add(uint32_t sum, const uint8_t *p, size_t n) {
    for (; n > 1; p += 2, n -= 2) sum += get16(p);
    return n ? sum + ((uint32_t)p[0] << 8) : sum;
}

static uint16_t folded(uint32_t sum) {
    while (sum >> 16) sum = (sum & 0xffff) + (sum >> 16);
    return (uint16_t)~sum;
}

// The bytes we send: the words, then a count that repeats every 256.
static uint8_t byte_at(const connection *c, uint64_t at) {
    return at < c->words_length ? (uint8_t)c->words[at] : (uint8_t)(at - c->words_length);
}

static uint32_t window(const connection *c) {
    if (c->kind != LOAD_UNREAD || c->state != OPEN) return WINDOW;
    uint32_t came = c->got - c->peer_first;
    return came < UNREAD_WINDOW ? UNREAD_WINDOW - came : 0;
}

// Adds one packet to the batch; the caller has seen that there is room.
static void packet(const connection *c, int flags, uint32_t sequence, size_t length) {
    uint8_t *ip = out[batched], *tcp = ip + 20, *o = tcp + 20;
    if (flags & SYN) {
        static const uint8_t options[12] = {2, 4, SEGMENT >> 8, SEGMENT & 0xff, 4, 2, 1, 3, 3, SCALE, 1, 1};
        memcpy(o, options, sizeof options);
        o += sizeof options;
    } else if (c->holes) {
        int n = c->holes < 3 ? c->holes : 3;
        o[0] = o[1] = 1, o[2] = 5, o[3] = (uint8_t)(2 + 8 * n), o += 4;
        for (int i = 0; i < n; i++, o += 8) put32(o, c->held[i].from), put32(o + 4, c->held[i].to);
        if (length > (size_t)(out[batched] + PACKET - o)) length = (size_t)(out[batched] + PACKET - o);
    }
    uint64_t at = (uint32_t)(sequence - c->first - 1);
    for (size_t i = 0; i < length; i++) o[i] = byte_at(c, at + i);
    size_t head = (size_t)(o - tcp), whole = 20 + head + length;
    memset(ip, 0, 20);
    ip[0] = 0x45, ip[8] = 64, ip[9] = 6;
    put16(ip + 2, (uint32_t)whole), put16(ip + 4, number++);
    put32(ip + 12, here), put32(ip + 16, there);
    put16(ip + 10, folded(add(0, ip, 20)));
    put16(tcp, c->port), put16(tcp + 2, there_port), put32(tcp + 4, sequence), put32(tcp + 8, flags & ACK ? c->got : 0);
    tcp[12] = (uint8_t)(head / 4 << 4), tcp[13] = (uint8_t)flags;
    uint32_t room = flags & SYN ? 65535 : window(c) >> SCALE;
    put16(tcp + 14, room < 65535 ? room : 65535), put32(tcp + 16, 0);
    put16(tcp + 16, folded(add(add(6 + (uint32_t)(head + length), ip + 12, 8), tcp, head + length)));
    batch[batched] = (csqtt_packet){ip, whole};
    batched++;
}

static void over(connection *c, int32_t *why) {
    if (!c->counted) {
        c->counted = true;
        if (why) ++*why;
        ended = now();
    }
    c->state = OVER;
}

static bool wants_fin(const connection *c) { return c->kind == LOAD_UP || c->peer_ended; }

// What this connection has to send now.
static void speak(connection *c, double t) {
    if (c->state == OPENING) {
        if (t - c->began > OPEN_WAIT) return over(c, &tally.silent);
        if (c->unknown) {  // what TCP answers; then asked again at once
            packet(c, RST, c->una, 0);
            c->unknown = false, c->sent_at = 0;
            return;
        }
        if (c->sent_at == 0 || t - c->sent_at > 1) packet(c, SYN, c->first, 0), c->sent_at = t;
        return;
    }
    if (c->state != OPEN) return;
    uint32_t end = c->first + 1 + (uint32_t)c->out_length;  // where our FIN stands
    if (c->again || (c->una != c->top && t - c->sent_at > SEND_AGAIN)) {
        uint32_t from = c->una;
        if (!c->mending || !c->again) {  // one loss slows the connection once
            c->calm = c->flight / 2 > 4 * c->segment ? c->flight / 2 : 4 * c->segment;
            c->flight = c->again ? c->calm : 2 * c->segment;
            c->mending = true, c->mend = c->top;
        }
        // a silence sends all the rest again, a hole only its first packet
        if (!c->again) c->next = from, c->mending = false;
        else if (before(from, end)) packet(c, ACK, from, end - from < c->segment ? end - from : c->segment);
        c->again = false, c->sent_at = t, c->repeats = 0;
    }
    uint32_t allowed = c->peer_window < c->flight ? c->peer_window : c->flight;
    while (batched < BATCH && before(c->next, end) && c->next - c->una < allowed) {
        uint32_t length = end - c->next, left = allowed - (c->next - c->una);
        if (length > c->segment) length = c->segment;
        if (length > left) length = left;
        size_t was = batched;
        packet(c, ACK | PSH, c->next, length);
        length = (uint32_t)(batch[was].length - 20 - (size_t)(out[was][32] >> 4) * 4);
        c->next += length, c->sent_at = t, c->due = 0;
    }
    if (batched < BATCH && wants_fin(c) && c->next == end) {
        packet(c, ACK | FIN, end, 0);
        c->next = end + 1, c->sent_at = t, c->due = 0;
    }
    if (before(c->top, c->next)) c->top = c->next;
    // the same answer several times tells the sender of a hole
    for (int n = c->holes ? c->due : c->due > 0; n > 0 && batched < BATCH; n--) packet(c, ACK, c->next, 0), c->due = 0;
    if (c->peer_ended && c->una == end + 1) c->state = OVER;
}

static void *sender(void *unused) {
    (void)unused;
    pthread_mutex_lock(&lock);
    for (int turn = 0;; turn++) {
        batched = 0;
        double t = now();
        for (int i = 0; i < used && batched < BATCH; i++) speak(&all[(i + turn) % used], t);
        if (batched) {
            size_t count = batched;
            pthread_mutex_unlock(&lock);
            csqtt_packets_in(batch, count);  // waits while the core is full
            pthread_mutex_lock(&lock);
            continue;
        }
        sending = false;
        struct timespec until;
        clock_gettime(CLOCK_REALTIME, &until);
        until.tv_nsec += 50 * 1000 * 1000;
        if (until.tv_nsec >= 1000000000) until.tv_sec++, until.tv_nsec -= 1000000000;
        if (used) pthread_cond_timedwait(&work, &lock, &until);
        else pthread_cond_wait(&work, &lock);
    }
    return NULL;
}

// Takes [from, to) in; what closes a hole moves `got`.
static void take(connection *c, uint32_t from, uint32_t to) {
    uint32_t most = c->got + window(c);
    if (before(most, to)) to = most;
    if (!before(from, to) || !before(c->got, to)) return;
    if (before(c->got, from)) {
        int i = 0;
        while (i < c->holes && before(c->held[i].to, from)) i++;
        if (i < c->holes && !before(to, c->held[i].from)) {
            span *s = &c->held[i];
            if (before(from, s->from)) s->from = from;
            if (before(s->to, to)) s->to = to;
            while (i + 1 < c->holes && !before(s->to, c->held[i + 1].from)) {
                if (before(s->to, c->held[i + 1].to)) s->to = c->held[i + 1].to;
                memmove(&c->held[i + 1], &c->held[i + 2], (size_t)(c->holes - i - 2) * sizeof(span));
                c->holes--;
            }
        } else if (c->holes < HOLES) {  // no room: it is sent again
            memmove(&c->held[i + 1], &c->held[i], (size_t)(c->holes - i) * sizeof(span));
            c->held[i] = (span){from, to};
            c->holes++;
        }
        return;
    }
    c->got = to;
    while (c->holes && !before(c->got, c->held[0].from)) {
        if (before(c->got, c->held[0].to)) c->got = c->held[0].to;
        memmove(&c->held[0], &c->held[1], (size_t)(c->holes - 1) * sizeof(span));
        c->holes--;
    }
}

static void hear(const uint8_t *ip, size_t length) {
    if (length < 40 || ip[0] >> 4 != 4 || ip[9] != 6 || get32(ip + 12) != there || get32(ip + 16) != here) return;
    size_t ihl = (size_t)(ip[0] & 15) * 4;
    if (ihl < 20 || length < ihl + 20) return;
    const uint8_t *tcp = ip + ihl;
    size_t head = (size_t)(tcp[12] >> 4) * 4;
    if (head < 20 || length < ihl + head || get16(tcp) != there_port) return;
    connection *c = NULL;
    for (int i = 0; i < used && !c; i++)
        if (all[i].port == get16(tcp + 2)) c = &all[i];
    if (!c || c->state == OVER || c->state == IDLE) return;
    uint32_t sequence = get32(tcp + 4), ack = get32(tcp + 8);
    const uint8_t *data = tcp + head;
    uint32_t size = (uint32_t)(length - ihl - head);
    int flags = tcp[13];
    double t = now();
    if (flags & RST) return over(c, &tally.refused);
    if (c->state == OPENING) {
        if ((flags & ACK) && ack != c->first + 1) c->unknown = true, c->una = ack;  // of a connection we do not have
        if (!(flags & SYN) || !(flags & ACK) || ack != c->first + 1) return;
        for (size_t i = 20; i < head && tcp[i];) {
            if (tcp[i] == 1) { i++; continue; }
            if (i + 1 >= head || tcp[i + 1] < 2) break;
            if (tcp[i] == 2 && i + 3 < head && get16(tcp + i + 2) >= 256 && get16(tcp + i + 2) < SEGMENT) c->segment = get16(tcp + i + 2);
            if (tcp[i] == 3 && i + 2 < head) c->peer_scale = tcp[i + 2] < 14 ? tcp[i + 2] : 14;
            i += tcp[i + 1];
        }
        c->state = OPEN, c->una = c->next = c->top = ack, c->peer_first = c->got = sequence + 1;
        c->peer_window = get16(tcp + 14), c->due = 1, c->heard_at = t;
        tally.opened++;
        if (t - c->began > tally.slowest_open) tally.slowest_open = t - c->began;
        return;
    }
    if (flags & SYN) { c->due++; return; }
    if (flags & ACK) {
        c->peer_window = (uint32_t)get16(tcp + 14) << c->peer_scale;
        if (before(c->una, ack) && !before(c->top, ack)) {
            if (c->kind == LOAD_UP) tally.bytes += ack - c->una, c->heard_at = t;
            c->una = ack, c->repeats = 0, c->sent_at = t;
            if (before(c->next, ack)) c->next = ack;
            if (c->mending && before(ack, c->mend)) c->again = true;  // the next hole of the same loss
            else c->mending = false;
            if (!c->mending && c->flight < FLIGHT) c->flight += c->flight < c->calm ? c->segment : c->segment * c->segment / c->flight + 1;
        } else if (ack == c->una && c->una != c->top && !size && ++c->repeats == 3) c->again = true;
    }
    uint32_t was = c->got;
    if (size) {
        if (c->kind != LOAD_UP)
            for (uint32_t i = 0; i < size; i++)
                if (data[i] != (uint8_t)(sequence - c->peer_first + i)) return over(c, &tally.wrong);
        take(c, sequence, sequence + size);
        if (c->due < 4) c->due++;
    }
    if (flags & FIN) {
        c->peer_fin_known = true, c->peer_fin = sequence + size;
        if (c->due < 4) c->due++;
    }
    if (c->got != was) {
        if (c->kind != LOAD_UP) tally.bytes += c->got - was;
        if (t - c->heard_at > tally.slowest_gap && c->kind != LOAD_UNREAD) tally.slowest_gap = t - c->heard_at;
        c->heard_at = t;
    }
    if (c->peer_fin_known && !c->peer_ended && c->got == c->peer_fin) {
        bool right = c->got - c->peer_first == (uint32_t)c->in_length;
        c->got++, c->peer_ended = true;
        if (!c->counted) {
            c->counted = true;
            ++*(right ? &tally.finished : &tally.wrong);
            ended = t;
        }
    }
}

int32_t load_address(const char *address) {
    struct in_addr a;
    if (!address || inet_pton(AF_INET, address, &a) != 1) return -1;
    pthread_mutex_lock(&lock);
    here = ntohl(a.s_addr);
    if (!started) {
        // touched now, so that it counts as the app's and not as the core's
        memset(out, 1, sizeof out), memset(all, 0, sizeof all);
        // other ports than the app's last life had: the other end may still hold its connections
        struct timespec t;
        clock_gettime(CLOCK_REALTIME, &t);
        seed = (unsigned)t.tv_nsec ^ (unsigned)t.tv_sec;
        next_port = (uint16_t)(FIRST_PORT + rand_r(&seed) % PORTS);
        pthread_t thread;
        started = pthread_create(&thread, NULL, sender, NULL) == 0;
        if (started) pthread_detach(thread);
    }
    pthread_mutex_unlock(&lock);
    return started ? 0 : -1;
}

void load_packets(void *context, const csqtt_packet *packets, size_t count) {
    (void)context;
    pthread_mutex_lock(&lock);
    for (size_t i = 0; i < count; i++) hear(packets[i].bytes, packets[i].length);
    if (!sending) sending = true, pthread_cond_signal(&work);
    pthread_mutex_unlock(&lock);
}

int32_t load_begin(const char *host, uint16_t port, int32_t kind, int32_t connections, uint64_t bytes_each) {
    struct in_addr a;
    if (!host || inet_pton(AF_INET, host, &a) != 1 || kind < LOAD_DOWN || kind > LOAD_UNREAD || connections < 1 || connections > LOAD_MOST ||
        bytes_each == 0 || bytes_each >= 1u << 30)
        return -1;
    pthread_mutex_lock(&lock);
    int32_t result = -1;
    if (started && !used) {
        there = ntohl(a.s_addr), there_port = port;
        memset(&tally, 0, sizeof tally), memset(all, 0, sizeof all);
        tally.asked = connections, began = ended = now();
        for (int i = 0; i < connections; i++) {
            connection *c = &all[i];
            c->state = OPENING, c->kind = kind, c->segment = SEGMENT, c->flight = 10 * SEGMENT, c->calm = FLIGHT, c->port = next_port, c->began = began;
            next_port = next_port + 1 < FIRST_PORT + PORTS ? next_port + 1 : FIRST_PORT;
            c->first = (uint32_t)rand_r(&seed) * 2654435761u;
            if (kind == LOAD_UP) strcpy(c->words, "u");
            else snprintf(c->words, sizeof c->words, "d%llu\n", (unsigned long long)bytes_each);
            c->words_length = (uint32_t)strlen(c->words);
            c->out_length = c->words_length + (kind == LOAD_UP ? bytes_each : 0);
            c->in_length = kind == LOAD_UP ? 64 : bytes_each;
        }
        used = connections, result = 0;
        pthread_cond_signal(&work);
    }
    pthread_mutex_unlock(&lock);
    return result;
}

int32_t load_state(load_result *result) {
    pthread_mutex_lock(&lock);
    int32_t left = 0;
    for (int i = 0; i < used; i++) left += !all[i].counted;
    if (result) *result = tally, result->seconds = (left ? now() : ended) - began;
    pthread_mutex_unlock(&lock);
    return left;
}

void load_end(load_result *result) {
    load_state(result);
    pthread_mutex_lock(&lock);
    static uint8_t bytes[LOAD_MOST][40];
    static csqtt_packet resets[LOAD_MOST];
    size_t count = 0;
    for (int i = 0; i < used; i++) {
        connection *c = &all[i];
        if (c->state != OPEN) continue;
        // bytes of their own: the sender may be handing its batch over right now
        uint8_t *ip = bytes[count], *tcp = ip + 20;
        memset(ip, 0, 40);
        ip[0] = 0x45, ip[3] = 40, ip[8] = 64, ip[9] = 6;
        put16(ip + 4, number++), put32(ip + 12, here), put32(ip + 16, there), put16(ip + 10, folded(add(0, ip, 20)));
        put16(tcp, c->port), put16(tcp + 2, there_port), put32(tcp + 4, c->una), put32(tcp + 8, c->got);
        tcp[12] = 0x50, tcp[13] = RST | ACK;
        put16(tcp + 16, folded(add(add(26, ip + 12, 8), tcp, 20)));
        resets[count] = (csqtt_packet){ip, 40};
        count++;
    }
    used = 0;
    pthread_mutex_unlock(&lock);
    if (count) csqtt_packets_in(resets, count);
}
