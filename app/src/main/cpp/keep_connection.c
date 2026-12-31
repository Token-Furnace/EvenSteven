/*
 * EvenSteven #1712 - keeps a working SIP connection when the DNS answer changes.
 *
 * Every time belle-sip (Linphone SDK 5.5.52) reuses a channel after the DNS
 * lifetime ran out, belle_sip_provider_get_channel() calls
 * belle_sip_channel_check_dns_reusability(), which resolves the name again. If
 * the server in use is missing from the new answer, channel_res_done()
 * (belle-sip/src/channel.c) closes the connection although it works. Inside a
 * call the next message goes to the server's address from Record-Route, often
 * a bare IP. The new TLS connection to it is refused, correctly, because the
 * certificate has no such name, and the ACK or BYE never leaves the phone.
 *
 * RFC 3261 section 18: "it is RECOMMENDED that connections be kept
 * open for some implementation-defined duration after the last message was sent
 * or received over that connection." RFC 3261 section 18.2.2 also needs it: a
 * response over a reliable transport "MUST be sent using the existing
 * connection to the source of the original request".
 *
 * So TLS and TCP channels are not resolved again while they are open. A closed
 * or failed connection is removed by belle-sip, and the next one looks the name
 * up again. UDP keeps the SDK's behaviour. Certificate checks are untouched.
 *
 * liblinphone.so calls its own exported function through the PLT. This library
 * depends on it and is loaded first, so the definition below wins, exactly as
 * in codec_guard.c.
 */
#include <android/log.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stddef.h>

#define EXPORT __attribute__((visibility("default")))

typedef struct _belle_sip_channel belle_sip_channel_t;

EXPORT void belle_sip_channel_check_dns_reusability(belle_sip_channel_t *channel);

static pthread_once_t g_once = PTHREAD_ONCE_INIT;
static int (*g_is_reliable)(const belle_sip_channel_t *);
static void (*g_original)(belle_sip_channel_t *);

static void find_originals(void) {
    /* Lookups through this handle start at liblinphone.so: the originals. */
    void *linphone = dlopen("liblinphone.so", RTLD_NOW);
    if (linphone != NULL) {
        g_is_reliable = (int (*)(const belle_sip_channel_t *))dlsym(
            linphone, "belle_sip_channel_is_reliable");
        g_original = (void (*)(belle_sip_channel_t *))dlsym(
            linphone, "belle_sip_channel_check_dns_reusability");
        if (g_original == belle_sip_channel_check_dns_reusability) g_original = NULL;
    }
    __android_log_print(g_is_reliable && g_original ? ANDROID_LOG_INFO : ANDROID_LOG_ERROR,
                        "EvenStevenSip", "keep working SIP connections: %s",
                        g_is_reliable && g_original ? "on" : "unexpected Linphone SDK");
}

EXPORT void belle_sip_channel_check_dns_reusability(belle_sip_channel_t *channel) {
    pthread_once(&g_once, find_originals);
    if (g_is_reliable != NULL && g_is_reliable(channel)) return;
    if (g_original != NULL) g_original(channel);
}
