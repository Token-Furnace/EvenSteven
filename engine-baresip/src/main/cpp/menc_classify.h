/*
 * Negotiated media-encryption classification from a MENC bevent text
 * (issue #44 HOLD(c) fix). Shared by jni_baresip_shim.c and the host
 * unit test in scripts/build-baresip.sh so the tested code is the
 * shipped code.
 *
 * The bevent text is "<menc_event>,<prm>" (baresip src/call.c "%u,%s").
 * For MENC_EVENT_SECURE the prm is module-generated (pinned v4.14.0):
 *   modules/srtp/srtp.c:      "<media>,<crypto_suite>"   (e.g. AEAD_AES_256_GCM_8)
 *   modules/dtls_srtp.c:      "<media>,RTP"|"<media>,RTCP"
 * A plain (unsecured) negotiation produces NO MENC event at all, which
 * the engine treats fail-closed for mandatory accounts (pending-connect
 * timeout). Returns SipMediaEncryption ordinals: 0 NONE (unparseable /
 * unknown — reported plain, never upgraded), 1 SRTP, 2 DTLS.
 */
#ifndef ES_MENC_CLASSIFY_H
#define ES_MENC_CLASSIFY_H

#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

static inline int negotiated_mode_from_menc_text(const char *text)
{
    if (!text)
        return 0;
    /* Only MENC_EVENT_SECURE (event 0) describes negotiated media.
     * VERIFY_REQUEST/PEER_VERIFIED (ZRTP, not built in this slice) and
     * any other event must never be classified as negotiated-secure. */
    const char *first_comma = strchr(text, ',');
    if (first_comma && first_comma > text) {
        int all_digits = 1;
        for (const char *p = text; p < first_comma; p++)
            if (*p < '0' || *p > '9') { all_digits = 0; break; }
        if (all_digits && atoi(text) != 0)
            return 0;
    }
    /* bevent text is "<event>,<prm>" and prm is "<media>,<detail>":
     * the detail token follows the LAST comma. */
    const char *comma = strrchr(text, ',');
    const char *prm = comma ? comma + 1 : text;
    if (strcmp(prm, "RTP") == 0 || strcmp(prm, "RTCP") == 0)
        return 2; /* DTLS module's secure prm (dtls_srtp.c) */
    if (strstr(prm, "AES") || strstr(prm, "GCM") || strstr(prm, "CM_") ||
        strstr(prm, "SHA1"))
        return 1; /* SRTP crypto-suite prm (srtp.c) */
    return 0;
}

/*
 * One "a=crypto" value: "<tag> <crypto-suite> inline:<key>" (RFC 4568
 * section 9.1). Usable means a suite that baresip's srtp module supports and
 * an inline key, the only key method that RFC defines. The signature is
 * libre's sdp_attr_h, so sdp_media_rattr_apply stops at the first usable one.
 */
static inline bool crypto_attr_is_usable(const char *name, const char *value,
                                         void *arg)
{
    static const char *const suites[] = {
        " AES_CM_128_HMAC_SHA1_32 ", " AES_CM_128_HMAC_SHA1_80 ",
        " AEAD_AES_128_GCM ", " AEAD_AES_256_GCM ",
    };
    (void)name;
    (void)arg;
    if (!value || !strstr(value, " inline:"))
        return false;
    for (size_t i = 0; i < sizeof(suites) / sizeof(suites[0]); i++)
        if (strstr(value, suites[i]))
            return true;
    return false;
}

#endif /* ES_MENC_CLASSIFY_H */
