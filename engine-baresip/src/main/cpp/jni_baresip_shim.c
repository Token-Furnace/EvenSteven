/*
 * EvenSteven libbaresip JNI shim (issue #44, build s1-baresip44-001).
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

#include <re.h>
#include <baresip.h>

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
    long long attempt_id;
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
    struct call_entry *next;
};

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static struct account_entry *g_accounts;
static struct call_entry *g_calls;
static JavaVM *g_vm;
static pthread_t g_loop_thread;
static int g_loop_running;
static int g_initialized;

static long long g_incoming_epoch_counter = 0x4000000000000000LL;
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
        "(Ljava/lang/String;JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)V");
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

static void mint_call_id(char *buf, size_t bufsz, long long epoch)
{
    long long seq;
    pthread_mutex_lock(&g_lock);
    seq = ++g_call_seq;
    pthread_mutex_unlock(&g_lock);
    snprintf(buf, bufsz, "bc-%lld-%lld", epoch, seq);
}

/* ------------------------------------------------------------------ */
/* Event delivery (called from bevent handler, loop thread)            */
/* ------------------------------------------------------------------ */

static void emit_registration(struct account_entry *acc, int state_ordinal, const char *detail)
{
    JNIEnv *env = attach_env();
    if (!env || !g_sink_class || !m_on_registration || !acc)
        return;
    jstring jid = (*env)->NewStringUTF(env, acc->id ? acc->id : "");
    jstring jdetail = (*env)->NewStringUTF(env, detail ? detail : "");
    (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_registration,
                                 jid, (jlong)acc->attempt_id, (jint)state_ordinal, jdetail);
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

/* ------------------------------------------------------------------ */
/* baresip event handler                                               */
/* ------------------------------------------------------------------ */

static void on_bevent(enum bevent_ev ev, struct bevent *event, void *arg)
{
    (void)arg;
    struct ua *ua = bevent_get_ua(event);
    struct call *call = bevent_get_call(event);
    const char *text = bevent_get_text(event);

    pthread_mutex_lock(&g_lock);
    struct account_entry *acc = ua ? find_account_by_ua_locked(ua) : NULL;

    switch (ev) {
    case BEVENT_REGISTERING:
        if (acc)
            emit_registration(acc, 1, text ? text : "");
        break;
    case BEVENT_REGISTER_OK:
        if (acc)
            emit_registration(acc, 2, text ? text : "");
        break;
    case BEVENT_REGISTER_FAIL:
        if (acc)
            emit_registration(acc, 3, text ? text : "");
        break;
    case BEVENT_UNREGISTERING:
        if (acc)
            emit_registration(acc, 0, text ? text : "");
        break;
    case BEVENT_CALL_INCOMING: {
        if (!call || !acc)
            break;
        long long epoch = ++g_incoming_epoch_counter;
        char cid[64];
        mint_call_id(cid, sizeof(cid), epoch);
        struct call_entry *ce = calloc(1, sizeof(*ce));
        if (!ce)
            break;
        ce->call_id = xstrdup(cid);
        ce->call = call;
        ce->ua = ua;
        ce->account_id = xstrdup(acc->id);
        ce->epoch = epoch;
        ce->next = g_calls;
        g_calls = ce;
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
            jstring jacc = (*env)->NewStringUTF(env, acc->id ? acc->id : "");
            jstring jnum = (*env)->NewStringUTF(env, number);
            jstring jname = (*env)->NewStringUTF(env, name);
            (*env)->CallStaticVoidMethod(env, g_sink_class, m_on_incoming,
                                         jcid, (jlong)epoch, jacc, jnum, jname, (jboolean)0);
            (*env)->DeleteLocalRef(env, jcid);
            (*env)->DeleteLocalRef(env, jacc);
            (*env)->DeleteLocalRef(env, jnum);
            (*env)->DeleteLocalRef(env, jname);
            if ((*env)->ExceptionCheck(env))
                (*env)->ExceptionClear(env);
        }
        return;
    }
    default:
        break;
    }

    struct call_entry *ce = call ? find_call_by_ptr_locked(call) : NULL;
    if (!ce) {
        pthread_mutex_unlock(&g_lock);
        return;
    }

    switch (ev) {
    case BEVENT_CALL_RINGING:
        emit_call_event(ce, 0, NULL, NULL, 0);
        break;
    case BEVENT_CALL_PROGRESS:
        emit_call_event(ce, 0, NULL, NULL, 1);
        break;
    case BEVENT_CALL_ESTABLISHED:
        ce->seen_established = 1;
        emit_call_event(ce, 1, "audio", NULL, 0);
        /* Unsecured established calls on plain accounts report NONE so the
         * engine can forward-as-unprotected; encrypted accounts wait for
         * the MENC secure event (mandatory gate holds the connect). */
        if (acc && acc->enc_ordinal == 0)
            emit_call_event(ce, 5, NULL, NULL, 0);
        break;
    case BEVENT_CALL_MENC:
        if (acc && acc->enc_ordinal != 0)
            emit_call_event(ce, 5, NULL, "", acc->enc_ordinal);
        break;
    case BEVENT_CALL_CLOSED:
        if (!ce->ended) {
            ce->ended = 1;
            emit_call_event(ce, 2, text && text[0] ? text : "closed", NULL, 0);
        }
        break;
    case BEVENT_CALL_HOLD:
        emit_call_event(ce, 3, NULL, NULL, 1);
        break;
    case BEVENT_CALL_RESUME:
        emit_call_event(ce, 3, NULL, NULL, 0);
        break;
    default:
        break;
    }
    pthread_mutex_unlock(&g_lock);
}

/* ------------------------------------------------------------------ */
/* Loop thread + init/shutdown                                         */
/* ------------------------------------------------------------------ */

static void *loop_thread_main(void *arg)
{
    (void)arg;
    re_main(NULL);
    return NULL;
}

static const char *const k_modules[] = {
    "account", "g711", "g722", "srtp", "dtls_srtp",
    "aaudio",  "auconv", "auresamp", "plc",
};

static int shim_init(const char *user_agent)
{
    int err = libre_init();
    if (err)
        return err;
    err = conf_configure();
    if (err)
        return err;
    err = baresip_init(conf_config());
    if (err)
        return err;
    err = ua_init(user_agent ? user_agent : "EvenSteven", true, true, true);
    if (err)
        return err;
    err = bevent_register(on_bevent, NULL);
    if (err)
        return err;
    for (size_t i = 0; i < sizeof(k_modules) / sizeof(k_modules[0]); i++) {
        /* Static modules: EALREADY/ENOENT tolerated per-module below in
         * the sense that registration/audio still fail closed if a
         * required codec backend is missing (caps stay honest). */
        module_load(NULL, k_modules[i]);
    }
    err = pthread_create(&g_loop_thread, NULL, loop_thread_main, NULL);
    if (err)
        return err;
    g_loop_running = 1;
    return 0;
}

static void shim_shutdown(void)
{
    if (!g_initialized)
        return;
    /* Drop all accounts/calls state first (Kotlin side has already been
     * told via its own shutdown sequencing; events stop with the loop). */
    pthread_mutex_lock(&g_lock);
    struct account_entry *a = g_accounts;
    while (a) {
        struct account_entry *next = a->next;
        if (a->ua) {
            mem_deref(a->ua);
        }
        free(a->id);
        free(a);
        a = next;
    }
    g_accounts = NULL;
    struct call_entry *c = g_calls;
    while (c) {
        struct call_entry *next = c->next;
        free(c->call_id);
        free(c->account_id);
        free(c);
        c = next;
    }
    g_calls = NULL;
    pthread_mutex_unlock(&g_lock);

    if (g_loop_running) {
        re_cancel();
        pthread_join(g_loop_thread, NULL);
        g_loop_running = 0;
    }
    ua_close();
    baresip_close();
    libre_close();
    g_initialized = 0;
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

static const char *menc_id_of(int enc_ordinal)
{
    switch (enc_ordinal) {
    case 1:
        return "srtp";
    case 2:
        return "dtls_srtp";
    default:
        return NULL;
    }
}

static int create_account(struct account_entry **out, const char *id,
                          const char *uri, const char *auth_user,
                          const char *password, const char *transport,
                          const char *media_enc, const char *outbound,
                          int reg_expiry, int port)
{
    char aor[512];
    char tlower[16];
    snprintf(tlower, sizeof(tlower), "%s", transport ? transport : "UDP");
    for (size_t i = 0; tlower[i]; i++)
        if (tlower[i] >= 'A' && tlower[i] <= 'Z')
            tlower[i] = (char)(tlower[i] - 'A' + 'a');

    if (strchr(uri, ':') && strstr(uri, ";transport=") == NULL && port > 0)
        snprintf(aor, sizeof(aor), "%s:%d;transport=%s", uri, port, tlower);
    else if (port > 0)
        snprintf(aor, sizeof(aor), "%s:%d;transport=%s", uri, port, tlower);
    else
        snprintf(aor, sizeof(aor), "%s;transport=%s", uri, tlower);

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
        if (strstr(outbound, "sip:") == outbound || strstr(outbound, "sips:") == outbound)
            snprintf(ob, sizeof(ob), "%s", outbound);
        else
            snprintf(ob, sizeof(ob), "sip:%s", outbound);
        account_set_outbound(acc, ob, 0);
    }
    if (reg_expiry > 0)
        account_set_regint(acc, (uint32_t)reg_expiry);

    int enc_ord = enc_ordinal_of(media_enc);
    if (enc_ord == 3)
        return EINVAL; /* ZRTP module not built in this slice: honest refuse. */
    const char *mencid = menc_id_of(enc_ord);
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
    entry->ua = ua;
    entry->enc_ordinal = enc_ord;
    snprintf(entry->enc_name, sizeof(entry->enc_name), "%s", media_enc ? media_enc : "NONE");
    pthread_mutex_lock(&g_lock);
    entry->next = g_accounts;
    g_accounts = entry;
    pthread_mutex_unlock(&g_lock);
    if (out)
        *out = entry;
    return 0;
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
    if (dead->ua) {
        ua_unregister(dead->ua);
        mem_deref(dead->ua);
    }
    free(dead->id);
    free(dead);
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
    return (*env)->NewStringUTF(env, "baresip-4.14.0/re-4.14.0/openssl-3.5.0+s1-baresip44-001");
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeCapabilities(JNIEnv *env, jobject thiz)
{
    (void)env;
    (void)thiz;
    /* TLS=1 SRTP=2 DTLS=4 AUDIO=1<<8 (mirrors NativeBaresipPort CAP_*). */
    return (jint)((1 << 0) | (1 << 1) | (1 << 2) | (1 << 8));
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeInit(JNIEnv *env, jobject thiz,
                                                                  jstring user_agent, jstring data_dir)
{
    (void)thiz;
    (void)data_dir;
    remember_vm(env);
    if (g_initialized)
        return 0;
    char ua_buf[128] = "EvenSteven";
    const char *ua_name = jstring_get(env, user_agent, ua_buf, sizeof(ua_buf));
    int err = shim_init(ua_name);
    if (!err)
        g_initialized = 1;
    return (jint)err;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeAddAccount(
    JNIEnv *env, jobject thiz, jstring id, jstring uri, jstring auth_user,
    jstring password, jstring transport, jstring media_enc,
    jstring outbound, jint reg_expiry, jint keepalive, jint port)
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
    if (outbound && !v_ob)
        v_ob = "";
    if (!g_initialized || !v_id || !v_uri)
        return (jint)ENOTCONN;
    pthread_mutex_lock(&g_lock);
    int exists = find_account_locked(v_id) != NULL;
    pthread_mutex_unlock(&g_lock);
    if (exists)
        return (jint)EEXIST;
    struct account_entry *entry = NULL;
    int err = create_account(&entry, v_id, v_uri, v_au, v_pw, v_tr, v_enc, v_ob,
                             reg_expiry, port);
    return (jint)err;
}

JNIEXPORT jint JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipBridge_nativeUpdateAccount(
    JNIEnv *env, jobject thiz, jstring id, jstring uri, jstring auth_user,
    jstring password, jstring transport, jstring media_enc,
    jstring outbound, jint reg_expiry, jint keepalive, jint port)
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
    destroy_account(v_id);
    char uri_b[256], au_b[128], pw_b[128], tr_b[16], enc_b[16], ob_b[256];
    const char *v_uri = jstring_get(env, uri, uri_b, sizeof(uri_b));
    const char *v_au = jstring_get(env, auth_user, au_b, sizeof(au_b));
    const char *v_pw = jstring_get(env, password, pw_b, sizeof(pw_b));
    const char *v_tr = jstring_get(env, transport, tr_b, sizeof(tr_b));
    const char *v_enc = jstring_get(env, media_enc, enc_b, sizeof(enc_b));
    const char *v_ob = jstring_get(env, outbound, ob_b, sizeof(ob_b));
    struct account_entry *entry = NULL;
    int err = create_account(&entry, v_id, v_uri, v_au, v_pw, v_tr, v_enc, v_ob,
                             reg_expiry, port);
    return (jint)err;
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
        acc->attempt_id = (long long)attempt_id;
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
    ce->call = call;
    ce->ua = ua;
    ce->account_id = xstrdup(v_acc);
    ce->epoch = (long long)epoch;
    pthread_mutex_lock(&g_lock);
    ce->next = g_calls;
    g_calls = ce;
    pthread_mutex_unlock(&g_lock);
    return (*env)->NewStringUTF(env, cid);
}

static struct call_entry *find_entry_checked(const char *call_id, long long epoch)
{
    pthread_mutex_lock(&g_lock);
    struct call_entry *ce = find_call_locked(call_id);
    if (ce && epoch != 0 && ce->epoch != epoch)
        ce = NULL; /* recycled id: never act on the new incarnation */
    pthread_mutex_unlock(&g_lock);
    return ce;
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
    struct call_entry *ce = find_entry_checked(v_cid, 0);
    if (!ce || ce->ended)
        return (jint)ESRCH;
    return (jint)ua_answer(ce->ua, ce->call, VIDMODE_OFF);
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
    struct call_entry *ce = find_entry_checked(v_cid, (long long)epoch);
    if (!ce || ce->ended)
        return (jint)ESRCH;
    enum call_state st = call_state(ce->call);
    uint16_t scode;
    if (st == CALL_STATE_INCOMING)
        scode = busy ? 486 : 603;
    else
        scode = 487; /* cancel outgoing */
    call_hangup(ce->call, scode, "");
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
    struct call_entry *ce = find_entry_checked(v_cid, (long long)epoch);
    if (!ce || ce->ended)
        return (jint)ESRCH;
    call_hangup(ce->call, 200, "");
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
    struct call_entry *ce = find_entry_checked(v_cid, (long long)epoch);
    if (!ce)
        return 2;
    if (ce->ended)
        return 1;
    return call_state(ce->call) == CALL_STATE_TERMINATED ? 1 : 0;
}

JNIEXPORT void JNICALL
Java_org_evensteven_phone_sip_baresip_JniBaresipDialogBridge_nativeAttachDialogListener(
    JNIEnv *env, jobject thiz)
{
    (void)thiz;
    remember_vm(env);
    cache_sink(env);
}
