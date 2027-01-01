// The load of the memory check: TCP connections whose packets go straight into the core, in the place of a VPN's. An ordinary
// app gets no packets of the phone, so it makes them itself. What arrives is checked and thrown away at once: no connection
// holds data, and all the memory of this file is fixed and touched before the core starts.
#ifndef CSQTT_LOAD_H
#define CSQTT_LOAD_H

#include <stddef.h>
#include <stdint.h>

#include "csqtt_core.h"

enum { LOAD_MOST = 200 };

enum {
    LOAD_DOWN = 0,    // asks the other end for bytes and reads them
    LOAD_UP = 1,      // sends bytes
    LOAD_UNREAD = 2,  // asks for bytes and reads none past the first 128 KB
};

typedef struct {
    int32_t asked, opened, finished, refused, silent, wrong;
    uint64_t bytes;
    double slowest_open, slowest_gap, seconds;  // the gap: nothing new came to a connection that waited
} load_result;

// The address the server gave the phone ("10.66.71.2"). Starts the sender's thread at the first call.
int32_t load_address(const char *address);

// The core's packets for the phone: hand it to csqtt_start as the packets callback.
void load_packets(void *context, const csqtt_packet *packets, size_t count);

// Opens the connections at once; load_state says how they fare, load_end ends what is left. One load at a time.
int32_t load_begin(const char *host, uint16_t port, int32_t kind, int32_t connections, uint64_t bytes_each);
int32_t load_state(load_result *result);  // the connections still at work
void load_end(load_result *result);

#endif
