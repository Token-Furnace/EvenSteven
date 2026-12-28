package org.evensteven.voicemail.omtp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import org.evensteven.voicemail.omtp.VvmImapExceptions.AuthErrorCode;
import org.evensteven.voicemail.omtp.VvmImapExceptions.InvalidResponseAuthException;
import org.junit.Test;

public class DigestMd5UtilsTest {

    @Test
    public void parsesValidChallengeAndComputesMutualRspAuth() throws Exception {
        String challenge =
                "realm=\"vvm.example.test\",nonce=\"OA6MG9tEQGm2hh\",qop=\"auth\",algorithm=md5-sess,charset=utf-8";
        Map<String, String> parsed = DigestMd5Utils.parseDigestMessage(challenge);
        assertEquals("vvm.example.test", parsed.get("realm"));
        assertEquals("OA6MG9tEQGm2hh", parsed.get("nonce"));
        assertEquals("utf-8", parsed.get("charset"));

        DigestMd5Utils.Data data =
                new DigestMd5Utils.Data(
                        "user@example.test",
                        "pässwörd", // UTF-8 test
                        "vvm.example.test",
                        "OA6MG9tEQGm2hh",
                        "00000001",
                        "OA6MHXh6VqTrRk",
                        "imap/vvm.example.test",
                        "auth",
                        true);
        String clientResp = data.createResponse();
        assertTrue(clientResp.contains("charset=utf-8"));
        assertTrue(clientResp.contains("response="));

        String validRspAuth = "rspauth=" + DigestMd5Utils.computeResponse(data, true);
        data.verifyResponseAuth(validRspAuth);

        try {
            data.verifyResponseAuth("rspauth=deadbeefdeadbeefdeadbeefdeadbeef");
            fail("expected InvalidResponseAuthException on bad rspauth");
        } catch (InvalidResponseAuthException expected) {
            // ok
        }
    }

    @Test
    public void rejectsMalformedDigestChallengesSafely() {
        String[] bad = {
            null,
            "",
            "   ",
            "realm=\"unterminated",
            "realm=\"abc\\",
            "realm=abc,",
            "realm=abc", // missing nonce
            "=novalue",
            "keyonly",
            "realm="
        };
        for (String c : bad) {
            try {
                DigestMd5Utils.parseDigestMessage(c);
                fail("expected IllegalArgumentException for: " + c);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    @Test
    public void mapsAllTs46Table5Errors() {
        assertEquals(AuthErrorCode.UNKNOWN_USER, VvmImapExceptions.mapTable5Error("unknown user"));
        assertEquals(AuthErrorCode.UNKNOWN_CLIENT, VvmImapExceptions.mapTable5Error("Unknown Client"));
        assertEquals(AuthErrorCode.INVALID_PASSWORD, VvmImapExceptions.mapTable5Error("invalid password"));
        assertEquals(
                AuthErrorCode.MAILBOX_NOT_INITIALIZED,
                VvmImapExceptions.mapTable5Error("mailbox not initialized"));
        assertEquals(
                AuthErrorCode.SERVICE_NOT_PROVISIONED,
                VvmImapExceptions.mapTable5Error("service is not provisioned"));
        assertEquals(
                AuthErrorCode.SERVICE_NOT_ACTIVATED,
                VvmImapExceptions.mapTable5Error("service is not activated"));
        assertEquals(AuthErrorCode.USER_IS_BLOCKED, VvmImapExceptions.mapTable5Error("user is blocked"));
        assertEquals(
                AuthErrorCode.APPLICATION_ERROR,
                VvmImapExceptions.mapTable5Error("application error"));
        assertEquals(AuthErrorCode.OTHER_AUTH_ERROR, VvmImapExceptions.mapTable5Error("weird error"));
    }
}
