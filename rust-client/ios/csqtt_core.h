// The core as a library, for the packet tunnel extension. What each call does: rust-client/face.rs.
#ifndef CSQTT_CORE_H
#define CSQTT_CORE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    const uint8_t *bytes;
    size_t length;
} csqtt_packet;

// A line of the core, UTF-8, not ended by a zero. kind 1: an event, as the program writes it to stdout; 2: a line for the log.
typedef void (*csqtt_line_callback)(void *context, int32_t kind, const uint8_t *text, size_t length);

// IP packets for the phone, at most 64 at once.
typedef void (*csqtt_packets_callback)(void *context, const csqtt_packet *packets, size_t count);

// Both callbacks come on the core's threads, may overlap, and must not wait. What they are handed is theirs until they return.

enum {
    CSQTT_OK = 0,
    CSQTT_STARTED_BEFORE = -1,  // a process has one run
    CSQTT_BAD_CALL = -2,        // a null pointer, text that is not UTF-8, a setting without "="
    CSQTT_NOT_RUNNING = -3,
    CSQTT_BUSY = -4,            // the core has 64 commands unread
    CSQTT_STILL_RUNNING = -5,
};

// arguments: the program's, without its name. settings: "NAME=value", what the program reads from its environment.
// Everything is copied before the call returns. The run's end is the line __CSQTT_EVENT__|EXIT|{"code":N}, always the last.
int32_t csqtt_start(const char *const *arguments, size_t argument_count,
                    const char *const *settings, size_t setting_count,
                    void *context, csqtt_line_callback line, csqtt_packets_callback packets);

// One line the program would read from stdin.
int32_t csqtt_command(const char *line);

// IP packets from the phone. Waits while the core has 256 unread; before the run is ready for them they are dropped.
void csqtt_packets_in(const csqtt_packet *packets, size_t count);

// Asks the run to end and waits for it: its exit code (0 or more), or CSQTT_STILL_RUNNING after milliseconds.
int32_t csqtt_stop(uint32_t milliseconds);

#ifdef __cplusplus
}
#endif

#endif
