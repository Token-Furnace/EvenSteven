/*
 * EvenSteven libbaresip JNI shim (issue #44, build s1-baresip44-005).
 *
 * Implements the JNI entry points declared by
 * org.evensteven.phone.sip.baresip.JniBaresipBridge (account lifecycle)
 * and JniBaresipDialogBridge (dialog operations), plus the two attach
 * entry points that prime callback state. Built by
 * scripts/build-baresip.sh against pinned baresip v4.14.0 + libre
 * v4.14.0 + OpenSSL 3.5.0 (see that script for the pin manifest).
 *
 * Threading: libre's re_main() runs on a dedicated pthread; all baresip
 * API calls from JNI entry points happen on the calling (Java) thread
 * while the loop thread delivers events. Event delivery into Kotlin goes
 * through BaresipNativeCallbackSink @JvmStatic dispatchers (primitive
 * args only), invoked on the loop thread after attaching to the VM.
 * The engine's poster confinement (BaresipSipEngine) captures epochs at
 * delivery time, so callbacks arriving here synchronously from a JNI
 * call are still safe: the engine queues them behind the initiating
 * method. Callbacks for a dialog carry the epoch minted at creation
 * (outgoing: Kotlin-minted, passed into nativeMakeCallOp; incoming:
 * minted here from a high-range atomic counter).
 *
 * Fail-closed: no callback is ever fabricated; unsupported media modes
 * are refused at the Kotlin port layer before the bridge is touched.
 * Encryption events: the account's configured mediaenc is pinned at
 * addAccount (srtp / dtls_srtp), so a MENC SECURE event means that mode
 * was negotiated. Unsecured established calls on encrypted accounts
 * emit no Encryption event, letting the engine's pending-connected
 * timeout terminate (mandatory) instead of flowing clear.
 */

#include <jni.h>

#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <android/log.h>
#include <sys/system_properties.h>

#include <re.h>
#include <rem.h>
#define DEBUG_MODULE "baresip_shim"
#define DEBUG_LEVEL 7
#include <re_dbg.h>
#include <baresip.h>
#include "account_uri.h"
#include "menc_classify.h"
#include "pcm_tap_ring.h"
#include "engine_loop.h"

/* ------------------------------------------------------------------ */
/* Small utilities                                                     */
/* ------------------------------------------------------------------ */

static char *xstrdup(const char *s)
{
    if (!s)
        return NULL;
    size_t n = strlen(s) + 1;
    char *p = malloc(n);
    if (p)
        memcpy(p, s, n);
    return p;
}

static const char *jstring_get(JNIEnv *env, jstring jstr, char *buf, size_t bufsz)
{
    if (!jstr)
        return NULL;
    const char *s = (*env)->GetStringUTFChars(env, jstr, NULL);
    if (!s)
        return NULL;
    if (buf && bufsz) {
        snprintf(buf, bufsz, "%s", s);
        (*env)->ReleaseStringUTFChars(env, jstr, s);
        return buf;
    }
    return s; /* caller must ReleaseStringUTFChars */
}

/* ------------------------------------------------------------------ */
/* State                                                               */
/* ------------------------------------------------------------------ */

struct account_entry {
    char *id;
    struct ua *ua;
    int enc_ordinal; /* SipMediaEncryption: NONE=0 SRTP=1 DTLS=2 ZRTP=3 */
    char enc_name[16];
    /* RFC 8599 Contact URI params ("pn-provider=...;pn-prid=...") for this
     * account, or NULL when none were supplied.
     *
     * WHAT IS DONE TODAY: the string is threaded end to end (Kotlin ->
     * JNI -> shim) and stored per account in this entry (owned here and
     * freed with the entry).
     *
     * WHAT IS NOT DONE TODAY: it is NOT emitted as a REGISTER Contact URI
     * parameter. baresip 4.14.0 has no account API to append Contact URI
     * params (account.c sip_params_decode ignores unknown AOR params and
     * libre's sipreg builds the Contact from the AOR), so this field is
     * only the seam for the future pinned-build baresip/libre patch. It is
     * deliberately NOT appended to the AOR passed to ua_alloc (baresip
     * would parse-ignore it and identity matching could break). SIP
     * x_headers is NOT equivalent: x_headers emits SIP headers, not Contact
     * URI params. */
    char *contact_params;
    /* Latest registration attemptId. baresip bevents carry no
     * per-transaction token (and one attempt can abort/retry/expire into
     * many bevents), so the shim echoes the newest attempt on every
     * registration callback. FIFO attribution desyncs permanently after
     * the first aborted/retried transaction; latest-echo can attribute
     * one stale terminal to the current attempt (bounded, self-corrects
     * next expiry cycle). Documented deviation: see port KDoc. */
    long long latest_attempt_id;
    struct account_entry *next;
};

struct call_entry {
    char *call_id;
    struct call *call;
    struct ua *ua;
    char *account_id;
    long long epoch;
    int ended;
    int seen_established;
    int negotiated_enc;  /* last mode a MENC event confirmed; 0 = none */
    struct call_entry *next;
};

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static struct account_entry *g_accounts;
static struct call_entry *g_calls;
static JavaVM *g_vm;
static struct engine_loop g_loop;
static int g_libre_ready;
static int g_initialized;

static long long g_incoming_epoch_counter = 0x4000000000000000LL;

/* Module-load outcomes feeding the capability mask (set in shim_init). */
static int g_mod_srtp, g_mod_dtls, g_mod_aaudio;
static long long g_call_seq = 0;

/* Cached sink class + method IDs (set at attach time, on a Java thread). */
static jclass g_sink_class;
static jmethodID m_on_registration;
static jmethodID m_on_incoming;
static jmethodID m_on_ringing;
static jmethodID m_on_connected;
static jmethodID m_on_ended;
static jmethodID m_on_remote_hold;
static jmethodID m_on_local_hold;
static jmethodID m_on_encryption;

static JNIEnv *attach_env(void)
{
    JNIEnv *env = NULL;
    if (!g_vm)
        return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK)
        return env;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK)
        return NULL;
    return env;
}

static void cache_sink(JNIEnv *env)
{
    if (g_sink_class)
        return;
    jclass cls = (*env)->FindClass(
        env, "org/evensteven/phone/sip/baresip/BaresipNativeCallbackSink");
    if (!cls) {
        (*env)->ExceptionClear(env);
        return;
    }
    g_sink_class = (jclass)(*env)->NewGlobalRef(env, cls);
    (*env)->DeleteLocalRef(env, cls);
    if (!g_sink_class)
        return;
    m_on_registration = (*env)->GetStaticMethodID(env, g_sink_class, "onRegistration",
        "(Ljava/lang/String;JILjava/lang/String;)V");
    m_on_incoming = (*env)->GetStaticMethodID(env, g_sink_class, "onIncomingCall",
        "(Ljava/lang/String;JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;ZZ)V");
    m_on_ringing = (*env)->GetStaticMethodID(env, g_sink_class, "onCallRinging",
        "(Ljava/lang/String;JZ)V");
    m_on_connected = (*env)->GetStaticMethodID(env, g_sink_class, "onCallConnected",
        "(Ljava/lang/String;JLjava/lang/String;)V");
    m_on_ended = (*env)->GetStaticMethodID(env, g_sink_class, "onCallEnded",
        "(Ljava/lang/String;JLjava/lang/String;)V");
    m_on_remote_hold = (*env)->GetStaticMethodID(env, g_sink_class, "onRemoteHold",
        "(Ljava/lang/String;JZ)V");
    m_on_local_hold = (*env)->GetStaticMethodID(env, g_sink_class, "onLocalHold",
        "(Ljava/lang/String;JZ)V");
    m_on_encryption = (*env)->GetStaticMethodID(env, g_sink_class, "onEncryption",
        "(Ljava/lang/String;JIZLjava/lang/String;)V");
    if (!m_on_registration || !m_on_incoming || !m_on_ringing || !m_on_connected ||
        !m_on_ended || !m_on_remote_hold || !m_on_local_hold || !m_on_encryption) {
        (*env)->ExceptionClear(env);
    }
}

/* ------------------------------------------------------------------ */
/* Map helpers (require g_lock held)                                  */
/* ------------------------------------------------------------------ */

static struct account_entry *find_account_locked(const char *id)
{
    for (struct account_entry *e = g_accounts; e; e = e->next)
        if (id && e->id && strcmp(e->id, id) == 0)
            return e;
    return NULL;
}

static struct account_entry *find_account_by_ua_locked(struct ua *ua)
{
    for (struct account_entry *e = g_accounts; e; e = e->next)
        if (e->ua == ua)
            return e;
    return NULL;
}

static struct call_entry *find_call_locked(const char *call_id)
{
    for (struct call_entry *e = g_calls; e; e = e->next)
        if (call_id && e->call_id && strcmp(e->call_id, call_id) == 0)
            return e;
    return NULL;
}

static struct call_entry *find_call_by_ptr_locked(struct call *call)
{
    for (struct call_entry *e = g_calls; e; e = e->next)
        if (e->call == call)
            return e;
    return NULL;
}

/* Caller must hold g_lock. */
static void mint_call_id_locked(char *buf, size_t bufsz, long long epoch)
{
    long long seq = ++g_call_seq;
    snprintf(buf, bufsz, "bc-%lld-%lld", epoch, seq);
}

static void mint_call_id(char *buf, size_t bufsz, long long epoch)
{
    pthread_mutex_lock(&g_lock);
    mint_call_id_locked(buf, bufsz, epoch);
    pthread_mutex_unlock(&g_lock);
}

/* ------------------------------------------------------------------ */
/* Event delivery (called from bevent handler, loop thread)            */
/* ------------------------------------------------------------------ */

static void emit_registration(const char *account_id, long long attempt_id,
                              int state_ordinal, const char *detail)
{
    JNIEnv *env = attach_env();
    if (!env || !g_sink_class || !m_on_registration || !account_id)
        return;
    jstring jid = (*env)->NewStringUTF(env, account_id);
    jstring jdetail = (*env)->NewStringUTF(env, detail ? detail : "");
    (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_registration,
                                 jid, (jlong)attempt_id, (jint)state_ordinal, jdetail);
    (*env)->DeleteLocalRef(env, jid);
    (*env)->DeleteLocalRef(env, jdetail);
    if ((*env)->ExceptionCheck(env))
        (*env)->ExceptionClear(env);
}

static void emit_call_event(struct call_entry *ce, int kind, const char *s1,
                            const char *s2, int flag)
{
    /* kind: 0 ringing(early=flag) 1 connected(codec=s1) 2 ended(reason=s1)
     *       3 remoteHold(flag) 4 localHold(flag) 5 encryption(modeOrd=flag, verified=s2!=NULL) */
    JNIEnv *env = attach_env();
    if (!env || !g_sink_class || !ce)
        return;
    jstring jid = (*env)->NewStringUTF(env, ce->call_id ? ce->call_id : "");
    switch (kind) {
    case 0:
        if (m_on_ringing)
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_ringing,
                                         jid, (jlong)ce->epoch, (jboolean)flag);
        break;
    case 1:
        if (m_on_connected) {
            jstring j1 = (*env)->NewStringUTF(env, s1 ? s1 : "");
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_connected,
                                         jid, (jlong)ce->epoch, j1);
            (*env)->DeleteLocalRef(env, j1);
        }
        break;
    case 2:
        if (m_on_ended) {
            jstring j1 = (*env)->NewStringUTF(env, s1 ? s1 : "closed");
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_ended,
                                         jid, (jlong)ce->epoch, j1);
            (*env)->DeleteLocalRef(env, j1);
        }
        break;
    case 3:
        if (m_on_remote_hold)
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_remote_hold,
                                         jid, (jlong)ce->epoch, (jboolean)flag);
        break;
    case 4:
        if (m_on_local_hold)
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_local_hold,
                                         jid, (jlong)ce->epoch, (jboolean)flag);
        break;
    case 5:
        if (m_on_encryption) {
            jstring j2 = (*env)->NewStringUTF(env, s2 ? s2 : "");
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_encryption,
                                         jid, (jlong)ce->epoch, (jint)flag,
                                         (jboolean)(s2 != NULL), j2);
            (*env)->DeleteLocalRef(env, j2);
        }
        break;
    default:
        break;
    }
    (*env)->DeleteLocalRef(env, jid);
    if ((*env)->ExceptionCheck(env))
        (*env)->ExceptionClear(env);
}

/*
 * True when the peer's newest SDP keeps the audio but carries no SRTP key.
 *
 * RFC 4568 section 7.1.4 lets a session be modified by a new offer/answer
 * exchange, and SRTP needs a valid "a=crypto" line in it (section 5.1.2).
 * baresip reports SECURE when it finds one and nothing at all when it is
 * gone, so the absence has to be looked for here. Audio port 0 means there
 * is no audio stream to judge (RFC 3264 section 8.2).
 *
 * DTLS-SRTP needs no such check: its module does not offer plain RTP/AVP as
 * an alternative, so libre itself refuses such a stream.
 */
static int remote_sdp_dropped_srtp(const struct call *call)
{
    struct sdp_media *m = stream_sdpmedia(audio_strm(call_audio(call)));
    if (!m || sdp_media_rport(m) == 0)
        return 0;
    return !sdp_media_rattr_apply(m, "crypto", crypto_attr_is_usable, NULL);
}

/* ------------------------------------------------------------------ */
/* baresip event handler                                               */
/* ------------------------------------------------------------------ */

static void on_bevent(enum bevent_ev ev, struct bevent *event, void *arg)
{
    (void)arg;
    struct ua *ua = bevent_get_ua(event);
    struct call *call = bevent_get_call(event);
    const char *text = bevent_get_text(event);

    /* Registration events: snapshot identity under lock, emit outside it
     * (a Kotlin listener re-entering the port must never deadlock). */
    if (ev == BEVENT_REGISTERING || ev == BEVENT_REGISTER_OK ||
        ev == BEVENT_REGISTER_FAIL || ev == BEVENT_UNREGISTERING) {
        char acc_id[128] = "";
        long long attempt = 0;
        int found = 0;
        pthread_mutex_lock(&g_lock);
        struct account_entry *acc = ua ? find_account_by_ua_locked(ua) : NULL;
        if (acc) {
            found = 1;
            snprintf(acc_id, sizeof(acc_id), "%s", acc->id ? acc->id : "");
            attempt = acc->latest_attempt_id;
        }
        pthread_mutex_unlock(&g_lock);
        if (found) {
            int ordinal = ev == BEVENT_REGISTERING ? 1
                        : ev == BEVENT_REGISTER_OK ? 2
                        : ev == BEVENT_REGISTER_FAIL ? 3 : 0;
            emit_registration(acc_id, attempt, ordinal, text ? text : "");
        }
        return;
    }

    if (ev == BEVENT_CALL_INCOMING) {
        if (!call || !ua)
            return;
        char cid[64];
        char acc_id[128] = "";
        long long epoch;
        pthread_mutex_lock(&g_lock);
        struct account_entry *acc = find_account_by_ua_locked(ua);
        if (!acc) {
            pthread_mutex_unlock(&g_lock);
            return;
        }
        epoch = ++g_incoming_epoch_counter;
        mint_call_id_locked(cid, sizeof(cid), epoch);
        struct call_entry *ce = calloc(1, sizeof(*ce));
        if (!ce) {
            pthread_mutex_unlock(&g_lock);
            return;
        }
        ce->call_id = xstrdup(cid);
        ce->call = mem_ref(call);
        ce->ua = ua;
        ce->account_id = xstrdup(acc->id);
        ce->epoch = epoch;
        ce->next = g_calls;
        g_calls = ce;
        snprintf(acc_id, sizeof(acc_id), "%s", acc->id ? acc->id : "");
        pthread_mutex_unlock(&g_lock);

        JNIEnv *env = attach_env();
        if (env && g_sink_class && m_on_incoming) {
            const char *peer = call_peeruri(call);
            const char *pname = call_peername(call);
            char number[128] = "";
            if (peer) {
                const char *at = strchr(peer, '@');
                const char *start = strstr(peer, ":");
                start = start ? start + 1 : peer;
                size_t len = at ? (size_t)(at - start) : strlen(start);
                if (len >= sizeof(number))
                    len = sizeof(number) - 1;
                memcpy(number, start, len);
                number[len] = '\0';
            }
            const char *name = (pname && pname[0]) ? pname : number;
            jstring jcid = (*env)->NewStringUTF(env, cid);
            jstring jacc = (*env)->NewStringUTF(env, acc_id);
            jstring jnum = (*env)->NewStringUTF(env, number);
            jstring jname = (*env)->NewStringUTF(env, name);
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_incoming,
                                         jcid, (jlong)epoch, jacc, jnum, jname, (jboolean)0,
                                         (jboolean)uri_host_is_anonymous(peer));
            (*env)->DeleteLocalRef(env, jcid);
            (*env)->DeleteLocalRef(env, jacc);
            (*env)->DeleteLocalRef(env, jnum);
            (*env)->DeleteLocalRef(env, jname);
            if ((*env)->ExceptionCheck(env))
                (*env)->ExceptionClear(env);
        }
        return;
    }

    /* Call events: snapshot under lock, emit outside. */
    struct call_entry snap;
    int have_snap = 0;
    int enc_ordinal = 0;
    int dropped_srtp = 0;
    /* Read before taking g_lock: no baresip call is made under it. */
    int no_srtp_key = ev == BEVENT_CALL_REMOTE_SDP && call &&
                      remote_sdp_dropped_srtp(call);
    struct call *release_call = NULL;
    pthread_mutex_lock(&g_lock);
    struct call_entry *ce = call ? find_call_by_ptr_locked(call) : NULL;
    if (ce && !(ev == BEVENT_CALL_CLOSED && ce->ended)) {
        struct account_entry *acc =
            ce->account_id ? find_account_locked(ce->account_id) : NULL;
        if (acc)
            enc_ordinal = acc->enc_ordinal;
        snap = *ce;
        snap.call_id = xstrdup(ce->call_id);
        snap.account_id = xstrdup(ce->account_id);
        have_snap = 1;
        if (ev == BEVENT_CALL_CLOSED) {
            ce->ended = 1;
            snap.ended = 1;
            /* Release our creation ref after the terminal emit below;
             * dialogState reads only the ended flag from here on. */
            release_call = ce->call;
            ce->call = NULL;
        }
        if (ev == BEVENT_CALL_ESTABLISHED)
            ce->seen_established = 1;
        if (ev == BEVENT_CALL_MENC)
            ce->negotiated_enc = negotiated_mode_from_menc_text(text);
        if (no_srtp_key && ce->negotiated_enc == 1 /* SRTP */) {
            ce->negotiated_enc = 0;
            dropped_srtp = 1;
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (!have_snap)
        return;

    switch (ev) {
    case BEVENT_CALL_RINGING:
        emit_call_event(&snap, 0, NULL, NULL, 0);
        break;
    case BEVENT_CALL_PROGRESS:
        emit_call_event(&snap, 0, NULL, NULL, 1);
        break;
    case BEVENT_CALL_ESTABLISHED:
        emit_call_event(&snap, 1, "audio", NULL, 0);
        if (enc_ordinal == 0)
            emit_call_event(&snap, 5, NULL, NULL, 0);
        break;
    case BEVENT_CALL_MENC: {
        /* Negotiated mode from the event itself (see classifier above),
         * never from account config. Plain negotiations emit no MENC
         * event at all, so a mandatory downgrade is caught by the
         * engine's pending-connected timeout; an unparseable or
         * non-SECURE prm classifies NONE here and terminates the same
         * way instead of being silently upgraded. */
        int negotiated = negotiated_mode_from_menc_text(text);
        emit_call_event(&snap, 5, NULL, "", negotiated);
        break;
    }
    case BEVENT_CALL_REMOTE_SDP:
        /* #50: the call was encrypted and no longer is. The engine ends it
         * when the user required encryption, else the screen warns. */
        if (dropped_srtp)
            emit_call_event(&snap, 5, NULL, NULL, 0);
        break;
    case BEVENT_CALL_CLOSED:
        emit_call_event(&snap, 2, text && text[0] ? text : "closed", NULL, 0);
        break;
    case BEVENT_CALL_HOLD:
        emit_call_event(&snap, 3, NULL, NULL, 1);
        break;
    case BEVENT_CALL_RESUME:
        emit_call_event(&snap, 3, NULL, NULL, 0);
        break;
    default:
        break;
    }
    free(snap.call_id);
    free(snap.account_id);
    if (release_call)
        mem_deref(release_call);
}

/* ------------------------------------------------------------------ */
/* #834 PCM tap: aufilt filter -> per-call SPSC rings -> JNI pull      */
/* ------------------------------------------------------------------ */

/*
 * The tap is an ordinary baresip audio filter registered from shim_init
 * after the module-load loop, so it runs LAST in the encode chain (after
 * auconv/auresamp: codec rate, encoder format) and FIRST in the decode
 * chain (aurecv processes its filter list in reverse order: decoder
 * output before auconv/auresamp). Encode = NEAR (microphone/uplink),
 * decode = FAR (peer downlink). The hooks only copy mono S16LE frames
 * into a lock-free ring; a Kotlin drain thread pulls them through JNI.
 * No JNI, allocation, blocking or logging happens on the audio thread,
 * and nothing is copied at all unless the drain enabled the tap for that
 * call (default-off: one atomic load and return).
 *
 * Ring memory is published once by pcm_tap_ring_alloc (audio setup
 * callback or the JNI enable call, serialized by g_lock) and never
 * reallocated while a call runs: a codec-rate change only updates the
 * observed rate carried with every drained frame.
 *
 * Tap entries are keyed by the shim call id (the callKey the Kotlin
 * engine reports) and refcounted with libre mem_ref/mem_deref. Units:
 * one held by the registry lookup in enable until disable, one per
 * attached aufilt state until the audio chain is flushed, and one per
 * in-flight JNI drain. The entry is unlinked from g_taps and freed at
 * zero refs. mem_deref is never called while g_lock is held (the
 * destructor itself takes g_lock to unlink).
 */

#define PCM_TAP_CAPACITY_MS 1500
#define PCM_TAP_STATS_SLOTS 8

/* Stats slots per direction, mirrored by BaresipTapPort.kt. */
enum pcm_tap_stat_slot {
    PTS_RATE = 0,      /* observed frame rate [Hz] */
    PTS_CAPACITY,      /* ring capacity [samples] */
    PTS_FILLED,        /* samples staged now */
    PTS_ENQUEUED,      /* samples copied into the ring */
    PTS_DROPPED,       /* samples dropped on overflow */
    PTS_OVERFLOWS,     /* overflow events (whole frames dropped) */
    PTS_PENDING_GAP,   /* dropped samples not yet consumed as a gap */
    PTS_REJECTED,      /* frames refused (format/channels) */
};

struct pcm_tap {
    char *call_id;
    struct pcm_tap *next;          /* g_taps, guarded by g_lock */
    _Atomic int enabled;          /* registry ref held until disabled */
    /*
     * Capture-time privacy gates (K3): checked on the audio thread BEFORE
     * any copy, so muted/paused audio never even enters the staging ring.
     * The Kotlin drainer additionally discards the ring on a transition.
     */
    _Atomic int near_muted;
    _Atomic int paused;
    struct pcm_tap_ring ring[TAP_RING_DIRS];
};

struct pcm_tap_enc_st {
    struct aufilt_enc_st base;
    struct pcm_tap *tap;
};

struct pcm_tap_dec_st {
    struct aufilt_dec_st base;
    struct pcm_tap *tap;
};

static struct pcm_tap *g_taps;     /* guarded by g_lock */

static void pcm_tap_destroy(void *arg)
{
    struct pcm_tap *t = arg;
    for (int i = 0; i < TAP_RING_DIRS; i++)
        pcm_tap_ring_free(&t->ring[i]);
    free(t->call_id);

    pthread_mutex_lock(&g_lock);
    struct pcm_tap **pp = &g_taps;
    while (*pp && *pp != t)
        pp = &(*pp)->next;
    if (*pp)
        *pp = t->next;
    pthread_mutex_unlock(&g_lock);
}

/* Caller must hold g_lock. */
static struct pcm_tap *pcm_tap_find_locked(const char *call_id)
{
    for (struct pcm_tap *t = g_taps; t; t = t->next)
        if (call_id && t->call_id && strcmp(t->call_id, call_id) == 0)
            return t;
    return NULL;
}

/* Takes a reference on the tap for [call_id] (never creates). */
static struct pcm_tap *pcm_tap_lookup_ref(const char *call_id)
{
    if (!call_id || !call_id[0])
        return NULL;
    pthread_mutex_lock(&g_lock);
    struct pcm_tap *t = pcm_tap_find_locked(call_id);
    if (t)
        mem_ref(t);
    pthread_mutex_unlock(&g_lock);
    return t;
}

/* Takes a reference on the tap for [call_id], creating it if needed. */
static struct pcm_tap *pcm_tap_ref(const char *call_id)
{
    if (!call_id || !call_id[0])
        return NULL;
    struct pcm_tap *t = pcm_tap_lookup_ref(call_id);
    if (t)
        return t;
    /* Allocate outside g_lock; the re-check makes concurrent creators
     * converge on one entry (the loser drops its own ref outside). */
    t = mem_zalloc(sizeof(*t), pcm_tap_destroy);
    if (!t)
        return NULL;
    t->call_id = xstrdup(call_id);
    if (!t->call_id) {
        mem_deref(t);
        return NULL;
    }
    pthread_mutex_lock(&g_lock);
    struct pcm_tap *existing = pcm_tap_find_locked(call_id);
    if (existing) {
        mem_ref(existing);
        pthread_mutex_unlock(&g_lock);
        mem_deref(t);
        return existing;
    }
    t->next = g_taps;
    g_taps = t;
    pthread_mutex_unlock(&g_lock);
    return t;
}

/*
 * Releases the registry unit taken by enable. The unit itself keeps the
 * entry alive, so a borrowed pointer obtained under g_lock may be
 * mem_deref'd once outside it (refcount is at least 1 until that deref).
 * Only the thread that exchanges enabled from 1 to 0 releases it.
 */
static void pcm_tap_disable(const char *call_id)
{
    struct pcm_tap *t;
    int was_enabled = 0;
    pthread_mutex_lock(&g_lock);
    t = pcm_tap_find_locked(call_id);
    if (t)
        was_enabled = atomic_exchange(&t->enabled, 0);
    pthread_mutex_unlock(&g_lock);
    if (was_enabled)
        mem_deref(t);
}

/* Records the chain rate and allocates this direction's ring when the tap
 * is enabled (idempotent, serialized by g_lock). */
static void pcm_tap_ensure_ring(struct pcm_tap *t, int dir, uint32_t rate_hz)
{
    struct pcm_tap_ring *r = &t->ring[dir];
    if (rate_hz)
        atomic_store_explicit(&r->rate, rate_hz, memory_order_relaxed);
    if (!atomic_load_explicit(&t->enabled, memory_order_relaxed))
        return;
    uint32_t rate = atomic_load_explicit(&r->rate, memory_order_relaxed);
    if (!rate)
        return;
    pthread_mutex_lock(&g_lock);
    pcm_tap_ring_alloc(r, rate, PCM_TAP_CAPACITY_MS);
    pthread_mutex_unlock(&g_lock);
}

/* Maps the audio object to its shim call id and attaches a tap. */
static int pcm_tap_setup(struct pcm_tap **out, int dir,
                         const struct audio *au, const struct aufilt_prm *prm)
{
    char call_id[64];
    int found = 0;
    *out = NULL;
    if (!au || !prm)
        return 0;
    pthread_mutex_lock(&g_lock);
    for (struct call_entry *ce = g_calls; ce; ce = ce->next) {
        if (ce->call && call_audio(ce->call) == au) {
            snprintf(call_id, sizeof(call_id), "%s",
                     ce->call_id ? ce->call_id : "");
            found = call_id[0] != '\0';
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (!found)
        return 0; /* not a call audio object: the filter stays inert */
    struct pcm_tap *t = pcm_tap_ref(call_id);
    if (!t) {
        /* Tap unavailable must never fail audio setup (K13): the call
         * proceeds without captions, exactly like stock baresip. */
        *out = NULL;
        return 0;
    }
    pcm_tap_ensure_ring(t, dir, prm->srate);
    *out = t;
    return 0;
}

/*
 * Copies one frame into [dir]'s ring. Audio-thread safe: no lock, no
 * allocation, no JNI, no logging.
 */
static void pcm_tap_capture(struct pcm_tap *t, int dir, const struct auframe *af)
{
    if (!t || !af ||
        !atomic_load_explicit(&t->enabled, memory_order_relaxed))
        return;
    /* Privacy gates before any copy (K3): a muted mic or a held call must
     * never stage audio. Acquire pairs with the JNI stores. */
    if (atomic_load_explicit(&t->paused, memory_order_acquire))
        return;
    if (dir == TAP_RING_NEAR &&
        atomic_load_explicit(&t->near_muted, memory_order_acquire))
        return;
    struct pcm_tap_ring *r = &t->ring[dir];
    if (af->fmt != AUFMT_S16LE || !af->sampv || af->ch == 0) {
        atomic_fetch_add_explicit(&r->rejected, 1, memory_order_relaxed);
        return;
    }
    atomic_store_explicit(&r->rate, af->srate, memory_order_relaxed);
    const int16_t *src = af->sampv;
    uint32_t frames = (uint32_t)(af->sampc / af->ch);
    if (af->ch == 1) {
        pcm_tap_ring_push(r, src, frames);
        return;
    }
    /* Multi-channel: stage channel 0 only, in bounded stack blocks. */
    int16_t mono[256];
    while (frames) {
        uint32_t n = frames < 256 ? frames : 256;
        for (uint32_t i = 0; i < n; i++)
            mono[i] = src[(size_t)i * af->ch];
        pcm_tap_ring_push(r, mono, n);
        src += (size_t)n * af->ch;
        frames -= n;
    }
}

static void pcm_tap_enc_destructor(void *arg)
{
    struct pcm_tap_enc_st *st = arg;
    list_unlink(&st->base.le);
    mem_deref(st->tap);
}

static void pcm_tap_dec_destructor(void *arg)
{
    struct pcm_tap_dec_st *st = arg;
    list_unlink(&st->base.le);
    mem_deref(st->tap);
}

static int pcm_tap_enc_setup(struct aufilt_enc_st **stp, void **ctx,
                            const struct aufilt *af, struct aufilt_prm *prm,
                            const struct audio *au)
{
    (void)ctx;
    if (!stp || !prm)
        return EINVAL;
    struct pcm_tap *t = NULL;
    int err = pcm_tap_setup(&t, TAP_RING_NEAR, au, prm);
    if (err)
        return err;
    if (!t) {
        *stp = NULL; /* tap unavailable: audio setup proceeds (K13) */
        return 0;
    }
    struct pcm_tap_enc_st *st = mem_zalloc(sizeof(*st), pcm_tap_enc_destructor);
    if (!st) {
        mem_deref(t);
        *stp = NULL; /* tap unavailable, audio setup proceeds (K13) */
        return 0;
    }
    st->base.af = af;
    st->tap = t;
    *stp = (struct aufilt_enc_st *)st;
    return 0;
}

static int pcm_tap_dec_setup(struct aufilt_dec_st **stp, void **ctx,
                            const struct aufilt *af, struct aufilt_prm *prm,
                            const struct audio *au)
{
    (void)ctx;
    if (!stp || !prm)
        return EINVAL;
    struct pcm_tap *t = NULL;
    int err = pcm_tap_setup(&t, TAP_RING_FAR, au, prm);
    if (err)
        return err;
    if (!t) {
        *stp = NULL; /* tap unavailable: audio setup proceeds (K13) */
        return 0;
    }
    struct pcm_tap_dec_st *st = mem_zalloc(sizeof(*st), pcm_tap_dec_destructor);
    if (!st) {
        mem_deref(t);
        *stp = NULL; /* tap unavailable, audio setup proceeds (K13) */
        return 0;
    }
    st->base.af = af;
    st->tap = t;
    *stp = (struct aufilt_dec_st *)st;
    return 0;
}

static int pcm_tap_enc(struct aufilt_enc_st *st, struct auframe *af)
{
    struct pcm_tap_enc_st *s = (struct pcm_tap_enc_st *)st;
    if (!s) return 0; /* tap unavailable: audio passes untouched */
    pcm_tap_capture(s->tap, TAP_RING_NEAR, af);
    return 0;
}

static int pcm_tap_dec(struct aufilt_dec_st *st, struct auframe *af)
{
    struct pcm_tap_dec_st *s = (struct pcm_tap_dec_st *)st;
    if (!s) return 0; /* tap unavailable: audio passes untouched */
    pcm_tap_capture(s->tap, TAP_RING_FAR, af);
    return 0;
}

static struct aufilt pcm_tap_filt = {
    .name = "pcmtap",
    .encupdh = pcm_tap_enc_setup,
    .ench = pcm_tap_enc,
    .decupdh = pcm_tap_dec_setup,
    .dech = pcm_tap_dec,
};

/* ------------------------------------------------------------------ */
/* JNI entry points: JniBaresipTapBridge (PCM tap pull)                */
/* ------------------------------------------------------------------ */

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipTapBridge_nativePcmTapEnableOp(
    JNIEnv *env, jobject thiz, jstring call_id, jboolean enable)
{
    (void)thiz;
    char cid[128];
    const char *v = jstring_get(env, call_id, cid, sizeof(cid));
    if (!g_initialized || !v)
        return (jint)ENOTCONN;
    if (!enable) {
        pcm_tap_disable(v);
        return 0;
    }
    struct pcm_tap *t = pcm_tap_ref(v);
    if (!t)
        return (jint)ENOMEM;
    if (atomic_exchange(&t->enabled, 1)) {
        mem_deref(t); /* already enabled: drop this extra ref */
    } else {
        /* This ref becomes the registry unit released at disable. */
        for (int i = 0; i < TAP_RING_DIRS; i++)
            pcm_tap_ensure_ring(t, i, 0);
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipTapBridge_nativePcmTapDrainOp(
    JNIEnv *env, jobject thiz, jstring call_id, jint dir, jshortArray out,
    jint max_samples)
{
    (void)thiz;
    char cid[128];
    const char *v = jstring_get(env, call_id, cid, sizeof(cid));
    if (!v || !out || dir < 0 || dir >= TAP_RING_DIRS || max_samples < 0)
        return 0;
    struct pcm_tap *t = pcm_tap_lookup_ref(v);
    if (!t)
        return -1; /* unknown call: the drainer stops */
    jsize len = (*env)->GetArrayLength(env, out);
    uint32_t max = (uint32_t)(max_samples < len ? max_samples : len);
    jshort *dst = (*env)->GetShortArrayElements(env, out, NULL);
    if (!dst) {
        if ((*env)->ExceptionCheck(env))
            (*env)->ExceptionClear(env);
        mem_deref(t);
        return 0;
    }
    /* Gap clamp with a signed guard: if head already passed a stale boundary
     * (episode merged into a pending gap), never pop across the next one. */
    uint32_t boundary = pcm_tap_ring_gap_boundary(&t->ring[dir]);
    if (boundary != UINT32_MAX) {
        uint32_t head = atomic_load_explicit(&t->ring[dir].head, memory_order_acquire);
        uint32_t to_boundary = boundary - head;
        if ((int32_t)to_boundary < 0)
            max = 0;
        else if (to_boundary < max)
            max = to_boundary;
    }
    uint32_t n = max == 0 ? 0 : pcm_tap_ring_pop(&t->ring[dir], (int16_t *)dst, max);
    (*env)->ReleaseShortArrayElements(env, out, dst, 0);
    mem_deref(t);
    return (jint)n;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipTapBridge_nativePcmTapRateOp(
    JNIEnv *env, jobject thiz, jstring call_id, jint dir)
{
    (void)thiz;
    char cid[128];
    const char *v = jstring_get(env, call_id, cid, sizeof(cid));
    if (!v || dir < 0 || dir >= TAP_RING_DIRS)
        return 0;
    struct pcm_tap *t = pcm_tap_lookup_ref(v);
    if (!t)
        return 0;
    jint rate = (jint)atomic_load_explicit(&t->ring[dir].rate, memory_order_relaxed);
    mem_deref(t);
    return rate;
}

JNIEXPORT jboolean JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipTapBridge_nativePcmTapStatsOp(
    JNIEnv *env, jobject thiz, jstring call_id, jlongArray out)
{
    (void)thiz;
    char cid[128];
    const char *v = jstring_get(env, call_id, cid, sizeof(cid));
    if (!v || !out)
        return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, out);
    if (len < PCM_TAP_STATS_SLOTS * TAP_RING_DIRS)
        return JNI_FALSE;
    struct pcm_tap *t = pcm_tap_lookup_ref(v);
    if (!t)
        return JNI_FALSE;
    jlong stats[PCM_TAP_STATS_SLOTS * TAP_RING_DIRS];
    for (int d = 0; d < TAP_RING_DIRS; d++) {
        struct pcm_tap_ring *r = &t->ring[d];
        jlong *s = stats + d * PCM_TAP_STATS_SLOTS;
        s[PTS_RATE] = (jlong)atomic_load_explicit(&r->rate, memory_order_relaxed);
        s[PTS_CAPACITY] = (jlong)atomic_load_explicit(&r->capacity, memory_order_relaxed);
        s[PTS_FILLED] = (jlong)pcm_tap_ring_filled(r);
        s[PTS_ENQUEUED] = (jlong)atomic_load_explicit(&r->enqueued, memory_order_relaxed);
        s[PTS_DROPPED] = (jlong)atomic_load_explicit(&r->dropped, memory_order_relaxed);
        s[PTS_OVERFLOWS] = (jlong)atomic_load_explicit(&r->overflows, memory_order_relaxed);
        s[PTS_PENDING_GAP] = (jlong)atomic_load_explicit(&r->pending_gap, memory_order_relaxed);
        s[PTS_REJECTED] = (jlong)atomic_load_explicit(&r->rejected, memory_order_relaxed);
    }
    (*env)->SetLongArrayRegion(env, out, 0, PCM_TAP_STATS_SLOTS * TAP_RING_DIRS, stats);
    mem_deref(t);
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipTapBridge_nativePcmTapConsumeGapOp(
    JNIEnv *env, jobject thiz, jstring call_id, jint dir)
{
    (void)thiz;
    char cid[128];
    const char *v = jstring_get(env, call_id, cid, sizeof(cid));
    if (!v || dir < 0 || dir >= TAP_RING_DIRS)
        return 0;
    struct pcm_tap *t = pcm_tap_lookup_ref(v);
    if (!t)
        return -1;
    jlong gap = (jlong)pcm_tap_ring_take_gap(&t->ring[dir]);
    mem_deref(t);
    return gap;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipTapBridge_nativePcmTapSetMutedOp(
    JNIEnv *env, jobject thiz, jstring call_id, jboolean muted)
{
    (void)thiz;
    char cid[128];
    const char *v = jstring_get(env, call_id, cid, sizeof(cid));
    if (!v)
        return (jint)EINVAL;
    struct pcm_tap *t = pcm_tap_lookup_ref(v);
    if (!t)
        return (jint)ENOENT;
    atomic_store_explicit(&t->near_muted, muted ? 1 : 0, memory_order_release);
    mem_deref(t);
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipTapBridge_nativePcmTapSetPausedOp(
    JNIEnv *env, jobject thiz, jstring call_id, jboolean paused)
{
    (void)thiz;
    char cid[128];
    const char *v = jstring_get(env, call_id, cid, sizeof(cid));
    if (!v)
        return (jint)EINVAL;
    struct pcm_tap *t = pcm_tap_lookup_ref(v);
    if (!t)
        return (jint)ENOENT;
    atomic_store_explicit(&t->paused, paused ? 1 : 0, memory_order_release);
    mem_deref(t);
    return 0;
}

/* ------------------------------------------------------------------ */
/* Loop thread + init/shutdown                                         */
/* ------------------------------------------------------------------ */

static const char *const k_modules[] = {
    "account", "g711", "g722", "srtp", "dtls_srtp",
    "aaudio",  "auconv", "auresamp", "plc",
};

/* Full teardown in baresip main.c order; safe to call after any partial
 * init stage (every closer tolerates never-initialized state), which is
 * what makes single-exit unwinding correct on every fail path. */
static void shim_teardown_logging(void);

static void shim_teardown_all(void)
{
    shim_teardown_logging();
    /* #834: unlink the PCM tap filter before baresip_close tears the audio
     * objects down; safe when it was never registered (zeroed le). */
    aufilt_unregister(&pcm_tap_filt);
    ua_close();
    module_app_unload();
    conf_close();
    baresip_close();
    mod_close();
    /* Joins libre's worker threads: a DNS lookup in flight holds this up. */
    re_thread_async_close();
    re_fhs_flush();
    /* No libre_close(): the libre context belongs to the thread that ran
     * libre_init() (thread-specific data), and this usually runs on the loop
     * thread. The context is small, holds no account data, and the next
     * shim_init() reuses it. */
}

/* Baresip log forwarding (issue #44 Defect E): baresip's default handler
 * writes to stderr, which Android drops. Forward to logcat under tag
 * EvenStevenBaresip. Level gate: system property
 * debug.evensteven.baresip.log = 1|debug enables LEVEL_DEBUG (proof/debug
 * builds, emulator setprop); default LEVEL_WARN so production stays quiet
 * but warnings (e.g. transport failures) are visible. Messages can carry
 * URIs but never credentials (baresip does not log auth secrets). */
static struct log g_baresip_log;
static int g_baresip_log_registered;

static void shim_baresip_log_h(uint32_t level, const char *msg)
{
    int prio = ANDROID_LOG_WARN;
    if (level == LEVEL_DEBUG)
        prio = ANDROID_LOG_DEBUG;
    else if (level == LEVEL_INFO)
        prio = ANDROID_LOG_INFO;
    else if (level == LEVEL_ERROR)
        prio = ANDROID_LOG_ERROR;
    __android_log_print(prio, "EvenStevenBaresip", "%s", msg ? msg : "");
}

/* Libre's own dbg output (DNS/TCP/TLS layer — the #44 110-stall suspects)
 * goes to libre's separate dbg system (stderr by default, dropped on
 * Android). Forward it to the same logcat tag; level raised only under
 * the same debug property gate. dbg_init sets level/flags only and does
 * not clear the handler (re/src/dbg/dbg.c), so order is safe. */
static void shim_libre_dbg_h(int level, const char *p, size_t len, void *arg)
{
    int prio = ANDROID_LOG_WARN;
    (void)arg;
    if (level >= 7)
        prio = ANDROID_LOG_DEBUG;
    else if (level >= 6)
        prio = ANDROID_LOG_INFO;
    else if (level <= 3)
        prio = ANDROID_LOG_ERROR;
    __android_log_print(prio, "EvenStevenBaresip", "%.*s", (int)len, p ? p : "");
}

static void shim_setup_logging(void)
{
    char prop[PROP_VALUE_MAX];
    int debug_on = 0;
    memset(&g_baresip_log, 0, sizeof(g_baresip_log));
    g_baresip_log.h = shim_baresip_log_h;
    log_register_handler(&g_baresip_log);
    g_baresip_log_registered = 1;
    log_enable_stdout(false);
    if (__system_property_get("debug.evensteven.baresip.log", prop) > 0 &&
        (strcmp(prop, "1") == 0 || strcmp(prop, "debug") == 0))
        debug_on = 1;
    log_level_set(debug_on ? LEVEL_DEBUG : LEVEL_WARN);
    if (debug_on)
        dbg_init(DBG_DEBUG, DBG_NONE);
    dbg_handler_set(shim_libre_dbg_h, NULL);
}

static void shim_teardown_logging(void)
{
    if (g_baresip_log_registered) {
        log_unregister_handler(&g_baresip_log);
        g_baresip_log_registered = 0;
    }
}

/* SIP TLS trust: SipTrustStore (Kotlin) writes the app's root list (Android
 * system store + bundled Mozilla roots + supplement, + lab CA in debug) to
 * <filesDir>/sip-trust/roots.pem before init. baresip's config parser turns
 * verify_server OFF when no CA file/path is configured, and Android has no
 * OpenSSL default store, so point sip.cafile at that file and force
 * verification on. Without the file, verification stays on and TLS fails
 * closed rather than trusting anything.
 *
 * Server-name binding (issue #51 remainder 5): pinned libre verifies the
 * certificate hostname against the dialed connection host: sip/transp.c
 * conn_send() calls tls_set_verify_server(conn->sc, host), and
 * src/tls/openssl/tls.c maps that to SSL_set1_host plus SNI for
 * hostnames, or the IP parameter for IP literals. The Kotlin port
 * preflight binds
 * Account.tlsServerName to that same dialed route host for direct TLS
 * accounts (SignalingRoute sets both to the route host) and refuses
 * mismatches before any bridge call, so the name libre verifies is
 * always the intended route host. The loopback plugin leg never reaches
 * native TLS: it is plaintext TCP to 127.0.0.1 and the network plugin
 * owns remote TLS verification. */
static void shim_apply_trust(const char *data_dir)
{
    struct config *cfg = conf_config();
    if (!cfg)
        return;
    int have_roots = 0;
    if (data_dir && data_dir[0]) {
        char path[sizeof(cfg->sip.cafile)];
        int n = snprintf(path, sizeof(path), "%s/sip-trust/roots.pem", data_dir);
        FILE *f = (n > 0 && (size_t)n < sizeof(path)) ? fopen(path, "r") : NULL;
        if (f) {
            fclose(f);
            str_ncpy(cfg->sip.cafile, path, sizeof(cfg->sip.cafile));
            have_roots = 1;
        }
    }
    if (!have_roots)
        cfg->sip.cafile[0] = '\0';
    /* Unconditional (ccpump defect on #560): baresip's Android config
     * template seeds sip_capath=/system/etc/security/cacerts; inheriting it
     * would verify against the platform store instead of failing closed
     * when our scoped roots file is missing. Only SipTrustStore's bundle
     * is trusted, ever. */
    cfg->sip.capath[0] = '\0';
    cfg->sip.verify_server = true;
}

static void shim_loop_teardown(void);

static int shim_init(const char *user_agent, const char *data_dir)
{
    int err;
    g_mod_srtp = g_mod_dtls = g_mod_aaudio = 0;
    if (!g_libre_ready) {
        err = libre_init();
        if (err) {
            libre_close();
            return err;
        }
        g_libre_ready = 1;
    }
    shim_setup_logging();
    /* Issue #44 Defect C permanent fix: point baresip's config path at the
     * app files dir BEFORE conf_configure. Without this, libre resolves
     * home via getpwuid(getuid()) -> ENOENT for Android app uids (no passwd
     * entry), and conf_configure fails before any path is usable. Kotlin
     * already plumbs filesDir as dataDir (EvenStevenApp Config). */
    if (data_dir && data_dir[0]) {
        char conf_path[512];
        int n = snprintf(conf_path, sizeof(conf_path), "%s/.baresip", data_dir);
        if (n > 0 && (size_t)n < sizeof(conf_path)) {
            err = conf_path_set(conf_path);
            if (err)
                goto fail_all;
        }
    }
    /* Mirror baresip main.c: conf_configure runs first and its failure
     * exits through the same teardown path (defaults only on success). */
    err = conf_configure();
    if (err)
        goto fail_all;
    shim_apply_trust(data_dir);
    /* Inbound (claude-s20 device finding): baresip defaults to
     * call_accept=no, so an INVITE only raises BEVENT_SIPSESS_CONN for a
     * UI module that calls ua_accept(); no such module is loaded and no
     * call ever rings. With it on, ua_accept() creates the call and raises
     * BEVENT_CALL_INCOMING, which the Kotlin engine turns into the
     * incoming-call flow (answer/decline stay UI-controlled via the
     * dialog port — accept here creates the dialog, it does not answer). */
    conf_config()->call.accept = true;
    /* Direct-line DNS (error 95 root cause, claude-s20): libre's DNS client
     * returns ENOTSUP when it has no nameserver list and getaddrinfo is off;
     * Android exposes no /etc/resolv.conf and baresip's
     * net.use_getaddrinfo defaults false, so every DIRECT hostname account
     * failed registration (SOCKS lines resolve at the proxy and worked).
     * Resolve via the system resolver. Covers A/AAAA; SRV-only names
     * (port-less accounts) still need the libre DNS client — our accounts
     * always carry explicit ports. */
    conf_config()->net.use_getaddrinfo = true;
    err = baresip_init(conf_config());
    if (err)
        goto fail_all;
    err = ua_init(user_agent ? user_agent : "EvenSteven", true, true, true);
    if (err)
        goto fail_all;
    /* Relayed inbound (claude-s20 device finding): relayed calls
     * (SOCKS+TURN, tailnet) offer media on 127.0.0.1, which baresip leaves
     * out of its local-address list -> incoming fails call_alloc with
     * "ua: no laddr for 127.0.0.1" (EINVAL). Add loopback AFTER ua_init so
     * no SIP listener is opened on it; it only matches loopback
     * destinations as a local media address. */
    {
        struct sa lo;
        err = sa_set_str(&lo, "127.0.0.1", 0);
        if (!err)
            err = net_add_address_ifname(baresip_network(), &lo, "lo");
        if (err)
            goto fail_all;
    }
    err = bevent_register(on_bevent, NULL);
    if (err)
        goto fail_all;
    /* Issue #882: module_load(NULL, ...) is undefined behaviour in libre
     * 4.14: pl_set_str() is a no-op for a NULL string (re/src/fmt/pl.c), so
     * load_module() formats an uninitialised struct pl for any module that
     * is not in the static table. On x86_64 the stack garbage produced
     * "module g722.so: Out of memory [12]" (measured, #882) where arm64
     * logged the honest "No such file or directory [2]". Pass the
     * configured module path - the same shape baresip's module_preload()
     * uses; the compiled static table is still tried first, so modules that
     * are present are unaffected. This removes the UB and the misleading
     * ENOMEM; it does not change REGISTER handling (RFC 3261 section 10). */
    char module_path[512];
    if (conf_get_str(conf_cur(), "module_path", module_path,
                     sizeof(module_path)))
        snprintf(module_path, sizeof(module_path), ".");
    for (size_t i = 0; i < sizeof(k_modules) / sizeof(k_modules[0]); i++) {
        int merr = module_load(module_path, k_modules[i]);
        if (merr == 0 || merr == EALREADY || merr == EEXIST) {
            if (strcmp(k_modules[i], "srtp") == 0)
                g_mod_srtp = 1;
            else if (strcmp(k_modules[i], "dtls_srtp") == 0)
                g_mod_dtls = 1;
            else if (strcmp(k_modules[i], "aaudio") == 0)
                g_mod_aaudio = 1;
        }
        /* Other module failures tolerated: capabilities stay honest via
         * the mask above; missing codecs fail calls closed downstream. */
    }
    /* #834 PCM tap: register after every module so the filter is last in
     * the encode chain and first in the decode chain (see the tap section).
     * aufilt_register sets enabled=true and appends to baresip_aufiltl(). */
    aufilt_register(baresip_aufiltl(), &pcm_tap_filt);
    err = engine_loop_start(&g_loop, shim_loop_teardown);
    if (err)
        goto fail_all;
    return 0;

fail_all:
    shim_teardown_all();
    return err;
}

/* Runs on the loop thread once re_main() has returned (engine_loop.h).
 * g_initialized is already 0, so no JNI entry point touches the engine. */
static void shim_loop_teardown(void)
{
    /* The engine that owned these events is closed. A replacement may already
     * have attached to the shared callback sink: tell it nothing. */
    bevent_unregister(on_bevent);
    /* Detach lists under lock; deref/free outside it (ua destruction may
     * synchronously emit bevents whose handler needs g_lock). */
    pthread_mutex_lock(&g_lock);
    struct account_entry *accounts = g_accounts;
    g_accounts = NULL;
    struct call_entry *calls = g_calls;
    g_calls = NULL;
    pthread_mutex_unlock(&g_lock);

    while (calls) {
        struct call_entry *next = calls->next;
        if (calls->call)
            mem_deref(calls->call);
        free(calls->call_id);
        free(calls->account_id);
        free(calls);
        calls = next;
    }
    while (accounts) {
        struct account_entry *next = accounts->next;
        if (accounts->ua)
            mem_deref(accounts->ua);
        free(accounts->id);
        free(accounts->contact_params);
        free(accounts);
        accounts = next;
    }
    shim_teardown_all();
    /* #834: sweep tap entries the drain side never disabled (engine
     * shutdown without a matching stop). One deref per entry releases the
     * registry unit; entries still referenced elsewhere stay until their
     * holder drops them. */
    pthread_mutex_lock(&g_lock);
    struct pcm_tap *taps = g_taps;
    g_taps = NULL;
    pthread_mutex_unlock(&g_lock);
    while (taps) {
        struct pcm_tap *next = taps->next;
        taps->next = NULL;
        mem_deref(taps);
        taps = next;
    }
    if (g_vm) {
        JNIEnv *env = NULL;
        if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK)
            (*g_vm)->DetachCurrentThread(g_vm);
    }
}

/* Called on the Android main thread: refuse new work, ask the loop to stop,
 * return. nativeInit answers EBUSY until the teardown is finished. */
static void shim_shutdown(void)
{
    if (!g_initialized)
        return;
    g_initialized = 0;
    engine_loop_request_stop(&g_loop);
}

/* ------------------------------------------------------------------ */
/* JNI helpers                                                         */
/* ------------------------------------------------------------------ */

static void remember_vm(JNIEnv *env)
{
    if (!g_vm)
        (*env)->GetJavaVM(env, &g_vm);
}

static int enc_ordinal_of(const char *name)
{
    if (!name)
        return 0;
    if (strcmp(name, "SRTP") == 0)
        return 1;
    if (strcmp(name, "DTLS") == 0)
        return 2;
    if (strcmp(name, "ZRTP") == 0)
        return 3;
    return 0;
}

static const char *menc_id_of(int enc_ordinal, int mandatory)
{
    switch (enc_ordinal) {
    case 1:
        return mandatory ? "srtp-mand" : "srtp";
    case 2:
        return "dtls_srtp";
    default:
        return NULL;
    }
}

static int create_account(struct account_entry **out, const char *id,
                          const char *uri, const char *auth_user,
                          const char *password, const char *transport,
                          const char *media_enc, int mandatory,
                          const char *outbound,
                          int reg_expiry, int port, const char *display_name,
                          const char *contact_params)
{
    char aor[512];
    char tlower[16];
    snprintf(tlower, sizeof(tlower), "%s", transport ? transport : "UDP");
    for (size_t i = 0; tlower[i]; i++)
        if (tlower[i] >= 'A' && tlower[i] <= 'Z')
            tlower[i] = (char)(tlower[i] - 'A' + 'a');

    if (account_uri_format(aor, sizeof(aor), uri, port, tlower))
        return EOVERFLOW;

    struct ua *ua = NULL;
    int err = ua_alloc(&ua, aor);
    if (err)
        return err;

    struct account *acc = ua_account(ua);
    if (auth_user && auth_user[0])
        account_set_auth_user(acc, auth_user);
    if (password && password[0])
        account_set_auth_pass(acc, password);
    if (outbound && outbound[0]) {
        char ob[256];
        if (outbound_uri_format(ob, sizeof(ob), outbound, tlower)) {
            mem_deref(ua);
            return EOVERFLOW;
        }
        account_set_outbound(acc, ob, 0);
    }
    if (reg_expiry > 0)
        account_set_regint(acc, (uint32_t)reg_expiry);
    /* Issue #516: From display name (empty = no display name sent). */
    if (display_name && display_name[0])
        account_set_display_name(acc, display_name);

    int enc_ord = enc_ordinal_of(media_enc);
    if (enc_ord == 3) {
        mem_deref(ua);
        return EINVAL; /* ZRTP module not built in this slice: honest refuse. */
    }
    const char *mencid = menc_id_of(enc_ord, mandatory);
    if (mencid) {
        err = account_set_mediaenc(acc, mencid);
        if (err) {
            mem_deref(ua);
            return err;
        }
    }

    struct account_entry *entry = calloc(1, sizeof(*entry));
    if (!entry) {
        mem_deref(ua);
        return ENOMEM;
    }
    entry->id = xstrdup(id);
    /* Stored only; never appended to the AOR passed to ua_alloc above.
     * See the struct account_entry comment: reserved seam for the future
     * pinned-build patch that will emit these RFC 8599 Contact URI params. */
    entry->contact_params =
        (contact_params && contact_params[0]) ? xstrdup(contact_params) : NULL;
    entry->ua = ua;
    entry->enc_ordinal = enc_ord;
    snprintf(entry->enc_name, sizeof(entry->enc_name), "%s", media_enc ? media_enc : "NONE");
    /* Unlinked on return: caller links via link_account (add), or swaps
     * atomically against the old entry (update). On dup-at-link the
     * caller destroys the unlinked entry via destroy_unlinked_entry. */
    if (out)
        *out = entry;
    return 0;
}

static void destroy_unlinked_entry(struct account_entry *entry)
{
    if (!entry)
        return;
    if (entry->ua)
        mem_deref(entry->ua);
    free(entry->id);
    free(entry->contact_params);
    free(entry);
}

/* Link an unlinked entry. Returns 0 or EEXIST (duplicate id). */
static int link_account(struct account_entry *entry)
{
    pthread_mutex_lock(&g_lock);
    if (find_account_locked(entry->id)) {
        pthread_mutex_unlock(&g_lock);
        return EEXIST;
    }
    entry->next = g_accounts;
    g_accounts = entry;
    pthread_mutex_unlock(&g_lock);
    return 0;
}

/* Destroy an already-unlinked account entry: unregister+deref the UA
 * (its destructor emits CALL_CLOSED terminals for linked call entries),
 * then detach+deref those call entries, then free. Lock must NOT be held
 * on entry (ua destruction emits bevents whose handler needs g_lock). */
static void destroy_account_entry(struct account_entry *dead)
{
    if (!dead)
        return;
    if (dead->ua) {
        ua_unregister(dead->ua);
        mem_deref(dead->ua);
    }
    pthread_mutex_lock(&g_lock);
    struct call_entry *dead_calls = NULL;
    struct call_entry **cp = &g_calls;
    while (*cp) {
        if ((*cp)->account_id && dead->id &&
            strcmp((*cp)->account_id, dead->id) == 0 &&
            (*cp)->ua == dead->ua) {
            struct call_entry *dc = *cp;
            *cp = dc->next;
            dc->next = dead_calls;
            dead_calls = dc;
        } else {
            cp = &(*cp)->next;
        }
    }
    pthread_mutex_unlock(&g_lock);
    while (dead_calls) {
        struct call_entry *next = dead_calls->next;
        if (dead_calls->call)
            mem_deref(dead_calls->call);
        free(dead_calls->call_id);
        free(dead_calls->account_id);
        free(dead_calls);
        dead_calls = next;
    }
    free(dead->id);
    free(dead->contact_params);
    free(dead);
}

static int destroy_account(const char *id)
{
    pthread_mutex_lock(&g_lock);
    struct account_entry **pp = &g_accounts;
    while (*pp && strcmp((*pp)->id, id) != 0)
        pp = &(*pp)->next;
    if (!*pp) {
        pthread_mutex_unlock(&g_lock);
        return ENOENT;
    }
    struct account_entry *dead = *pp;
    *pp = dead->next;
    pthread_mutex_unlock(&g_lock);
    destroy_account_entry(dead);
    return 0;
}

/* ------------------------------------------------------------------ */
/* JNI entry points: JniBaresipBridge (account)                        */
/* ------------------------------------------------------------------ */

JNIEXPORT jstring JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeRevisionString(JNIEnv *env, jobject thiz)
{
    (void)thiz;
    remember_vm(env);
    return (*env)->NewStringUTF(env, "baresip-4.14.0/re-4.14.0/openssl-3.5.0+s1-baresip44-005");
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeCapabilities(JNIEnv *env, jobject thiz)
{
    (void)env;
    (void)thiz;
    /* TLS=1 SRTP=2 DTLS=4 CALL_STATS=1<<6 AUDIO=1<<8 (mirrors
     * NativeBaresipPort CAP_*). SRTP/DTLS/AUDIO bits follow actual
     * module-load outcomes. CALL_STATS is compile-time: this shim always
     * exports nativeCallStatsOp and reads only public baresip/re API
     * (stream metrics + RTCP stats), so the bit is honest whenever this
     * library is loaded. */
    int mask = (1 << 0); /* TLS: OpenSSL is linked in, always present. */
    if (g_mod_srtp)
        mask |= (1 << 1);
    if (g_mod_dtls)
        mask |= (1 << 2);
    mask |= (1 << 6);
    if (g_mod_aaudio)
        mask |= (1 << 8);
    return (jint)mask;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeInit(JNIEnv *env, jobject thiz,
                                                                  jstring user_agent, jstring data_dir)
{
    (void)thiz;
    remember_vm(env);
    if (g_initialized)
        return 0;
    /* One engine at a time: the previous one may still be winding down. */
    if (engine_loop_reap(&g_loop))
        return (jint)EBUSY;
    char ua_buf[128] = "EvenSteven";
    char dir_buf[200];
    const char *ua_name = jstring_get(env, user_agent, ua_buf, sizeof(ua_buf));
    const char *dir = data_dir ? jstring_get(env, data_dir, dir_buf, sizeof(dir_buf)) : NULL;
    int err = shim_init(ua_name, dir);
    if (!err)
        g_initialized = 1;
    return (jint)err;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeAddAccount(
    JNIEnv *env, jobject thiz, jstring id, jstring uri, jstring auth_user,
    jstring password, jstring transport, jstring media_enc, jboolean mandatory,
    jstring outbound, jint reg_expiry, jint keepalive, jint port, jstring display_name,
    jstring contact_params)
{
    (void)thiz;
    (void)keepalive;
    char id_b[128], uri_b[256], au_b[128], pw_b[128], tr_b[16], enc_b[16], ob_b[256];
    const char *v_id = jstring_get(env, id, id_b, sizeof(id_b));
    const char *v_uri = jstring_get(env, uri, uri_b, sizeof(uri_b));
    const char *v_au = jstring_get(env, auth_user, au_b, sizeof(au_b));
    const char *v_pw = jstring_get(env, password, pw_b, sizeof(pw_b));
    const char *v_tr = jstring_get(env, transport, tr_b, sizeof(tr_b));
    const char *v_enc = jstring_get(env, media_enc, enc_b, sizeof(enc_b));
    const char *v_ob = jstring_get(env, outbound, ob_b, sizeof(ob_b));
    char dn_b[128];
    const char *v_dn = jstring_get(env, display_name, dn_b, sizeof(dn_b));
    if (outbound && !v_ob)
        v_ob = "";
    if (!g_initialized || !v_id || !v_uri)
        return (jint)ENOTCONN;
    pthread_mutex_lock(&g_lock);
    int exists = find_account_locked(v_id) != NULL;
    pthread_mutex_unlock(&g_lock);
    if (exists)
        return (jint)EEXIST;
    /* Contact params are dynamic: no fixed stack buffer, no silent truncation. */
    const char *v_cp = contact_params
        ? (*env)->GetStringUTFChars(env, contact_params, NULL) : NULL;
    struct account_entry *entry = NULL;
    int err = create_account(&entry, v_id, v_uri, v_au, v_pw, v_tr, v_enc, mandatory ? 1 : 0, v_ob,
                             reg_expiry, port, v_dn, v_cp);
    if (contact_params && v_cp)
        (*env)->ReleaseStringUTFChars(env, contact_params, v_cp);
    if (err)
        return (jint)err;
    err = link_account(entry);
    if (err) {
        destroy_unlinked_entry(entry);
        return (jint)err;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeUpdateAccount(
    JNIEnv *env, jobject thiz, jstring id, jstring uri, jstring auth_user,
    jstring password, jstring transport, jstring media_enc, jboolean mandatory,
    jstring outbound, jint reg_expiry, jint keepalive, jint port, jstring display_name,
    jstring contact_params)
{
    (void)thiz;
    (void)keepalive;
    char id_b[128];
    const char *v_id = jstring_get(env, id, id_b, sizeof(id_b));
    if (!g_initialized || !v_id)
        return (jint)ENOTCONN;
    pthread_mutex_lock(&g_lock);
    int exists = find_account_locked(v_id) != NULL;
    pthread_mutex_unlock(&g_lock);
    if (!exists)
        return (jint)ENOENT;
    char uri_b[256], au_b[128], pw_b[128], tr_b[16], enc_b[16], ob_b[256];
    const char *v_uri = jstring_get(env, uri, uri_b, sizeof(uri_b));
    const char *v_au = jstring_get(env, auth_user, au_b, sizeof(au_b));
    const char *v_pw = jstring_get(env, password, pw_b, sizeof(pw_b));
    const char *v_tr = jstring_get(env, transport, tr_b, sizeof(tr_b));
    const char *v_enc = jstring_get(env, media_enc, enc_b, sizeof(enc_b));
    const char *v_ob = jstring_get(env, outbound, ob_b, sizeof(ob_b));
    char dn_b[128];
    const char *v_dn = jstring_get(env, display_name, dn_b, sizeof(dn_b));
    /* Alloc the replacement FIRST (unlinked): on any failure the old
     * account stays live and linked, matching the Kotlin adapter's
     * keep-id-on-error state (soak review bug). Only on alloc success
     * do we swap: unlink old + link new under one lock hold, then
     * destroy the old entry outside the lock (its UA destructor emits
     * call terminals while call entries are still linked). */
    /* Contact params are dynamic: no fixed stack buffer, no silent truncation. */
    const char *v_cp = contact_params
        ? (*env)->GetStringUTFChars(env, contact_params, NULL) : NULL;
    struct account_entry *entry = NULL;
    int err = create_account(&entry, v_id, v_uri, v_au, v_pw, v_tr, v_enc, mandatory ? 1 : 0, v_ob,
                             reg_expiry, port, v_dn, v_cp);
    if (contact_params && v_cp)
        (*env)->ReleaseStringUTFChars(env, contact_params, v_cp);
    if (err)
        return (jint)err;
    struct account_entry *old = NULL;
    pthread_mutex_lock(&g_lock);
    struct account_entry **pp = &g_accounts;
    while (*pp && strcmp((*pp)->id, v_id) != 0)
        pp = &(*pp)->next;
    if (*pp) {
        old = *pp;
        *pp = old->next;
        entry->next = g_accounts;
        g_accounts = entry;
    }
    pthread_mutex_unlock(&g_lock);
    if (!old) {
        destroy_unlinked_entry(entry);
        return (jint)ENOENT;
    }
    destroy_account_entry(old);
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeRemoveAccountOp(
    JNIEnv *env, jobject thiz, jstring id)
{
    (void)thiz;
    char id_b[128];
    const char *v_id = jstring_get(env, id, id_b, sizeof(id_b));
    if (!g_initialized || !v_id)
        return (jint)ENOTCONN;
    return (jint)destroy_account(v_id);
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeRegisterOp(
    JNIEnv *env, jobject thiz, jstring id, jboolean refresh, jlong attempt_id)
{
    (void)thiz;
    (void)refresh;
    char id_b[128];
    const char *v_id = jstring_get(env, id, id_b, sizeof(id_b));
    if (!g_initialized || !v_id)
        return (jint)ENOTCONN;
    pthread_mutex_lock(&g_lock);
    struct account_entry *acc = find_account_locked(v_id);
    struct ua *ua = acc ? acc->ua : NULL;
    if (acc)
        acc->latest_attempt_id = (long long)attempt_id;
    pthread_mutex_unlock(&g_lock);
    if (!ua)
        return (jint)ENOENT;
    return (jint)ua_register(ua);
}

JNIEXPORT void JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeShutdownOp(JNIEnv *env, jobject thiz)
{
    (void)env;
    (void)thiz;
    shim_shutdown();
}

JNIEXPORT void JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeAttachAccountListener(
    JNIEnv *env, jobject thiz)
{
    (void)thiz;
    remember_vm(env);
    cache_sink(env);
}

/* ------------------------------------------------------------------ */
/* JNI entry points: JniBaresipDialogBridge (dialog)                   */
/* ------------------------------------------------------------------ */

JNIEXPORT jstring JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeMakeCallOp(
    JNIEnv *env, jobject thiz, jstring account_id, jstring target,
    jboolean video, jlong epoch)
{
    (void)thiz;
    if (video)
        return NULL; /* caps.video=false upstream; honest refuse */
    char acc_b[128], tgt_b[512];
    const char *v_acc = jstring_get(env, account_id, acc_b, sizeof(acc_b));
    const char *v_tgt = jstring_get(env, target, tgt_b, sizeof(tgt_b));
    if (!g_initialized || !v_acc || !v_tgt)
        return NULL;
    pthread_mutex_lock(&g_lock);
    struct account_entry *acc = find_account_locked(v_acc);
    struct ua *ua = acc ? acc->ua : NULL;
    pthread_mutex_unlock(&g_lock);
    if (!ua)
        return NULL;

    struct call *call = NULL;
    int err = ua_connect(ua, &call, NULL, v_tgt, VIDMODE_OFF);
    if (err || !call)
        return NULL;

    char cid[64];
    mint_call_id(cid, sizeof(cid), (long long)epoch);
    struct call_entry *ce = calloc(1, sizeof(*ce));
    if (!ce)
        return NULL;
    ce->call_id = xstrdup(cid);
    ce->call = mem_ref(call);
    ce->ua = ua;
    ce->account_id = xstrdup(v_acc);
    ce->epoch = (long long)epoch;
    pthread_mutex_lock(&g_lock);
    ce->next = g_calls;
    g_calls = ce;
    int already_terminated = (call_state(call) == CALL_STATE_TERMINATED);
    if (already_terminated)
        ce->ended = 1;
    pthread_mutex_unlock(&g_lock);
    if (already_terminated) {
        /* Peer rejected before our entry existed: the bevent found no
         * entry and emitted nothing. Synthesize the one terminal event
         * now that the entry (and its epoch-checked identity) exists,
         * then release our creation ref (no CLOSED will come for it). */
        struct call_entry snap = *ce;
        snap.call_id = xstrdup(ce->call_id);
        snap.account_id = xstrdup(ce->account_id);
        emit_call_event(&snap, 2, "rejected", NULL, 0);
        free(snap.call_id);
        free(snap.account_id);
        pthread_mutex_lock(&g_lock);
        mem_deref(ce->call);
        ce->call = NULL;
        pthread_mutex_unlock(&g_lock);
    }
    return (*env)->NewStringUTF(env, cid);
}

struct call_snapshot {
    struct call *call; /* mem_ref'd: caller mem_deref's after use */
    struct ua *ua;
    int ended;
};

static int snapshot_call(const char *call_id, long long epoch, struct call_snapshot *out)
{
    memset(out, 0, sizeof(*out));
    pthread_mutex_lock(&g_lock);
    struct call_entry *ce = find_call_locked(call_id);
    if (!ce || (epoch != 0 && ce->epoch != epoch)) {
        pthread_mutex_unlock(&g_lock);
        return -1;
    }
    out->call = ce->call ? mem_ref(ce->call) : NULL;
    out->ua = ce->ua ? mem_ref(ce->ua) : NULL;
    out->ended = ce->ended;
    pthread_mutex_unlock(&g_lock);
    /* Entry found: call may be NULL only post-close (ended set), which
     * callers check before touching call/ua. */
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeAnswerOp(
    JNIEnv *env, jobject thiz, jstring call_id, jboolean video)
{
    (void)thiz;
    if (video)
        return (jint)EINVAL;
    char cid_b[128];
    const char *v_cid = jstring_get(env, call_id, cid_b, sizeof(cid_b));
    if (!g_initialized || !v_cid)
        return (jint)ENOTCONN;
    struct call_snapshot snap;
    if (snapshot_call(v_cid, 0, &snap) != 0 || snap.ended) {
        if (snap.call)
            mem_deref(snap.call);
        if (snap.ua)
            mem_deref(snap.ua);
        return (jint)ESRCH;
    }
    int err = ua_answer(snap.ua, snap.call, VIDMODE_OFF);
    mem_deref(snap.call);
    if (snap.ua)
        mem_deref(snap.ua);
    return (jint)err;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeDeclineOp(
    JNIEnv *env, jobject thiz, jstring call_id, jlong epoch, jboolean busy)
{
    (void)thiz;
    char cid_b[128];
    const char *v_cid = jstring_get(env, call_id, cid_b, sizeof(cid_b));
    if (!g_initialized || !v_cid)
        return (jint)ENOTCONN;
    struct call_snapshot snap;
    if (snapshot_call(v_cid, (long long)epoch, &snap) != 0 || snap.ended) {
        if (snap.call)
            mem_deref(snap.call);
        if (snap.ua)
            mem_deref(snap.ua);
        return (jint)ESRCH;
    }
    enum call_state st = call_state(snap.call);
    uint16_t scode;
    if (st == CALL_STATE_INCOMING)
        scode = busy ? 486 : 603;
    else
        scode = 487; /* cancel outgoing */
    call_hangup(snap.call, scode, "");
    mem_deref(snap.call);
    if (snap.ua)
        mem_deref(snap.ua);
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeHangupOp(
    JNIEnv *env, jobject thiz, jstring call_id, jlong epoch)
{
    (void)thiz;
    char cid_b[128];
    const char *v_cid = jstring_get(env, call_id, cid_b, sizeof(cid_b));
    if (!g_initialized || !v_cid)
        return (jint)ENOTCONN;
    struct call_snapshot snap;
    if (snapshot_call(v_cid, (long long)epoch, &snap) != 0 || snap.ended) {
        if (snap.call)
            mem_deref(snap.call);
        if (snap.ua)
            mem_deref(snap.ua);
        return (jint)ESRCH;
    }
    call_hangup(snap.call, 200, "");
    mem_deref(snap.call);
    if (snap.ua)
        mem_deref(snap.ua);
    return 0;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeDialogStateOp(
    JNIEnv *env, jobject thiz, jstring call_id, jlong epoch)
{
    (void)thiz;
    char cid_b[128];
    const char *v_cid = jstring_get(env, call_id, cid_b, sizeof(cid_b));
    if (!g_initialized || !v_cid)
        return 2;
    struct call_snapshot snap;
    if (snapshot_call(v_cid, (long long)epoch, &snap) != 0) {
        if (snap.call)
            mem_deref(snap.call);
        if (snap.ua)
            mem_deref(snap.ua);
        return 2;
    }
    int state = (snap.ended || !snap.call ||
                 call_state(snap.call) == CALL_STATE_TERMINATED) ? 1 : 0;
    if (snap.call)
        mem_deref(snap.call);
    if (snap.ua)
        mem_deref(snap.ua);
    return state;
}

/* ------------------------------------------------------------------ */
/* Per-call media statistics (#754 Defect A on baresip)                */
/* ------------------------------------------------------------------ */

/* Slot layout of nativeCallStatsOp's jlongArray. Keep in sync with
 * NativeCallStats in BaresipDialogPort.kt. Every value is a real counter
 * read from the pinned baresip/re public API: stream metrics
 * (baresip.h stream_metric_get_*) and stream_rtcp_stats
 * (re_rtp.h struct rtcp_stats). An absent stream stays 0, which the
 * Kotlin side treats as "no received media", never as a fabricated rate. */
enum call_stats_slot {
    CS_AUDIO_RX_PACKETS = 0,
    CS_AUDIO_RX_BYTES,
    CS_AUDIO_TX_PACKETS,
    CS_AUDIO_TX_BYTES,
    CS_AUDIO_RX_BITRATE, /* bits/s, baresip 3 s window */
    CS_AUDIO_TX_BITRATE,
    CS_AUDIO_RX_ERR,
    CS_AUDIO_TX_ERR,
    CS_VIDEO_RX_PACKETS,
    CS_VIDEO_RX_BYTES,
    CS_VIDEO_TX_PACKETS,
    CS_VIDEO_TX_BYTES,
    CS_VIDEO_RX_BITRATE,
    CS_VIDEO_TX_BITRATE,
    CS_VIDEO_RX_ERR,
    CS_VIDEO_TX_ERR,
    CS_RTCP_RX_SENT,    /* RTP packets the peer received, as of its last RTCP */
    CS_RTCP_RX_LOST,
    CS_RTCP_RX_JIT_US,
    CS_RTCP_RTT_US,
    CS_RTCP_TX_SENT,    /* our RTP packets sent, per the last RTCP snapshot */
    CS_RTCP_TX_LOST,
    CS_RTCP_TX_JIT_US,
    CS_AUDIO_RX_SRATE,
    CS_SLOT_COUNT
};

/* Eight consecutive RTP slots for one stream; all-zero for an absent one. */
static void fill_rtp_slots(jlong *v, const struct stream *strm)
{
    if (!strm)
        return;
    v[0] = (jlong)stream_metric_get_rx_n_packets(strm);
    v[1] = (jlong)stream_metric_get_rx_n_bytes(strm);
    v[2] = (jlong)stream_metric_get_tx_n_packets(strm);
    v[3] = (jlong)stream_metric_get_tx_n_bytes(strm);
    v[4] = (jlong)stream_metric_get_rx_bitrate(strm);
    v[5] = (jlong)stream_metric_get_tx_bitrate(strm);
    v[6] = (jlong)stream_metric_get_rx_n_err(strm);
    v[7] = (jlong)stream_metric_get_tx_n_err(strm);
}

JNIEXPORT jlongArray JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeCallStatsOp(
    JNIEnv *env, jobject thiz, jstring call_id)
{
    (void)thiz;
    char cid_b[128];
    const char *v_cid = jstring_get(env, call_id, cid_b, sizeof(cid_b));
    if (!g_initialized || !v_cid)
        return NULL;
    struct call_snapshot snap;
    if (snapshot_call(v_cid, 0, &snap) != 0 || snap.ended || !snap.call) {
        if (snap.call)
            mem_deref(snap.call);
        if (snap.ua)
            mem_deref(snap.ua);
        return NULL;
    }

    jlong v[CS_SLOT_COUNT];
    memset(v, 0, sizeof(v));

    struct audio *au = call_audio(snap.call);
    struct video *vid = call_video(snap.call);
    struct stream *as = audio_strm(au);
    struct stream *vs = video_strm(vid);

    fill_rtp_slots(v + CS_AUDIO_RX_PACKETS, as);
    fill_rtp_slots(v + CS_VIDEO_RX_PACKETS, vs);

    /* rx/tx are snapshots refreshed only when an RTCP SR/RR is processed
     * (stream_process_rtcp -> rtcp_stats), so a change between two reads is
     * real RTCP evidence, not an RTP-derived guess. */
    const struct rtcp_stats *rtcp = stream_rtcp_stats(as);
    if (rtcp) {
        v[CS_RTCP_RX_SENT] = (jlong)rtcp->rx.sent;
        v[CS_RTCP_RX_LOST] = (jlong)rtcp->rx.lost;
        v[CS_RTCP_RX_JIT_US] = (jlong)rtcp->rx.jit;
        v[CS_RTCP_RTT_US] = (jlong)rtcp->rtt;
        v[CS_RTCP_TX_SENT] = (jlong)rtcp->tx.sent;
        v[CS_RTCP_TX_LOST] = (jlong)rtcp->tx.lost;
        v[CS_RTCP_TX_JIT_US] = (jlong)rtcp->tx.jit;
    }
    const struct aucodec *ac = audio_codec(au, false);
    if (ac)
        v[CS_AUDIO_RX_SRATE] = (jlong)ac->srate;

    /* The call ref keeps the streams alive until the reads above are done. */
    mem_deref(snap.call);
    if (snap.ua)
        mem_deref(snap.ua);

    jlongArray out = (*env)->NewLongArray(env, CS_SLOT_COUNT);
    if (!out)
        return NULL;
    (*env)->SetLongArrayRegion(env, out, 0, CS_SLOT_COUNT, v);
    return out;
}

JNIEXPORT void JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeAttachDialogListener(
    JNIEnv *env, jobject thiz)
{
    (void)thiz;
    remember_vm(env);
    cache_sink(env);
}
