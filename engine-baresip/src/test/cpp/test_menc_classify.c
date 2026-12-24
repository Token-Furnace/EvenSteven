/* Host unit test for negotiated_mode_from_menc_text (issue #44 HOLD(c)).
 * Compiled and run by scripts/build-baresip.sh with the host compiler.
 * Distinguishes configured vs negotiated: SRTP-configured accounts whose
 * negotiation came up plain must classify NONE (downgrade visible),
 * SRTP-secured must classify SRTP, DTLS-secured must classify DTLS. */
#include <assert.h>
#include <stdio.h>
#include "../../main/cpp/menc_classify.h"

int main(void)
{
    /* SRTP-secured prm (modules/srtp/srtp.c MENC_EVENT_SECURE) */
    assert(negotiated_mode_from_menc_text("0,audio,AEAD_AES_256_GCM_8") == 1);
    assert(negotiated_mode_from_menc_text("0,audio,AES_CM_128_HMAC_SHA1_80") == 1);
    /* DTLS-secured prm (modules/dtls_srtp/dtls_srtp.c) */
    assert(negotiated_mode_from_menc_text("0,audio,RTP") == 2);
    assert(negotiated_mode_from_menc_text("0,audio,RTCP") == 2);
    /* Non-SECURE events (VERIFY_REQUEST=1, PEER_VERIFIED=2) never
     * classify as negotiated-secure, even with secure-looking prms. */
    assert(negotiated_mode_from_menc_text("1,audio,AEAD_AES_256_GCM_8") == 0);
    assert(negotiated_mode_from_menc_text("2,audio,RTCP") == 0);
    assert(negotiated_mode_from_menc_text("0") == 0);
    /* Plain/unknown negotiations report NONE — never upgraded. */
    assert(negotiated_mode_from_menc_text(NULL) == 0);
    assert(negotiated_mode_from_menc_text("") == 0);
    assert(negotiated_mode_from_menc_text("0,audio") == 0);
    assert(negotiated_mode_from_menc_text("garbage") == 0);
    /* Bare prm without event prefix (defensive). */
    assert(negotiated_mode_from_menc_text("AEAD_AES_128_GCM") == 1);
    /* #50: is there still an SRTP key in the peer's newest SDP? */
    assert(crypto_attr_is_usable("crypto",
        "1 AES_CM_128_HMAC_SHA1_80 inline:WVNfX19zZW1jdGwgKCkgewkyMjA7fQp9CnVubGVz", NULL));
    assert(crypto_attr_is_usable("crypto", "2 AEAD_AES_256_GCM inline:abc|2^20", NULL));
    assert(!crypto_attr_is_usable("crypto", "1 F8_128_HMAC_SHA1_80 inline:abc", NULL));
    assert(!crypto_attr_is_usable("crypto", "1 AES_CM_128_HMAC_SHA1_80 uri:abc", NULL));
    assert(!crypto_attr_is_usable("crypto", NULL, NULL));
    printf("test_menc_classify: PASS\n");
    return 0;
}
