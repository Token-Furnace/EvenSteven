/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Modified for EvenSteven VVM prototype (2026): removed Android dependencies,
 * fixed bounds/null checks in DigestMessageParser, added UTF-8 charset support,
 * added constant-time rspauth comparison, redacted sensitive values.
 */
package org.evensteven.voicemail.omtp;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Pure-JVM RFC 2831 DIGEST-MD5 SASL utilities, adapted from AOSP Dialer. */
public final class DigestMd5Utils {

    public static final String DIGEST_CHARSET = "charset";
    public static final String DIGEST_USERNAME = "username";
    public static final String DIGEST_REALM = "realm";
    public static final String DIGEST_NONCE = "nonce";
    public static final String DIGEST_NC = "nc";
    public static final String DIGEST_CNONCE = "cnonce";
    public static final String DIGEST_URI = "digest-uri";
    public static final String DIGEST_RESPONSE = "response";
    public static final String DIGEST_QOP = "qop";
    public static final String DIGEST_ALGORITHM = "algorithm";

    private static final String RESPONSE_AUTH_HEADER = "rspauth=";
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private DigestMd5Utils() {}

    public static final class Data {
        public final String username;
        public final String password;
        public final String realm;
        public final String nonce;
        public final String nc;
        public final String cnonce;
        public final String digestUri;
        public final String qop;
        public final boolean useUtf8;

        public Data(
                String username,
                String password,
                String realm,
                String nonce,
                String nc,
                String cnonce,
                String digestUri,
                String qop,
                boolean useUtf8) {
            this.username = username == null ? "" : username;
            this.password = password == null ? "" : password;
            this.realm = realm == null ? "" : realm;
            this.nonce = nonce == null ? "" : nonce;
            this.nc = nc == null ? "00000001" : nc;
            this.cnonce = cnonce == null ? createCnonce() : cnonce;
            this.digestUri = digestUri == null ? "" : digestUri;
            this.qop = qop == null ? "auth" : qop;
            this.useUtf8 = useUtf8;
        }

        public static Data fromChallenge(
                String username, String password, String host, Map<String, String> challenge) {
            String realm = challenge.getOrDefault(DIGEST_REALM, "");
            String nonce = challenge.get(DIGEST_NONCE);
            if (nonce == null || nonce.isEmpty()) {
                throw new IllegalArgumentException("nonce missing from DIGEST-MD5 challenge");
            }
            String qopRaw = challenge.getOrDefault(DIGEST_QOP, "auth");
            if (!supportsAuthQop(qopRaw)) {
                throw new IllegalArgumentException("server does not offer qop=auth");
            }
            String charsetVal = challenge.getOrDefault(DIGEST_CHARSET, "");
            boolean utf8 = "utf-8".equalsIgnoreCase(charsetVal);
            return new Data(
                    username,
                    password,
                    realm,
                    nonce,
                    "00000001",
                    createCnonce(),
                    "imap/" + host,
                    "auth",
                    utf8);
        }

        private static boolean supportsAuthQop(String qopRaw) {
            if (qopRaw == null || qopRaw.isEmpty()) {
                return false;
            }
            for (String token : qopRaw.split(",")) {
                if ("auth".equalsIgnoreCase(token.trim())) {
                    return true;
                }
            }
            return false;
        }

        public static String createCnonce() {
            byte[] rawBytes = new byte[12];
            new SecureRandom().nextBytes(rawBytes);
            return Base64.getEncoder().encodeToString(rawBytes);
        }

        /** Verifies server {@code rspauth=...} in constant time to defeat MITM/spoofing. */
        public void verifyResponseAuth(String serverResponse) throws VvmImapExceptions.ImapException {
            if (serverResponse == null) {
                throw new VvmImapExceptions.InvalidResponseAuthException("null response-auth");
            }
            String trimmed = serverResponse.trim();
            if (!trimmed.startsWith(RESPONSE_AUTH_HEADER)) {
                throw new VvmImapExceptions.InvalidResponseAuthException("rspauth= prefix missing");
            }
            String actual = trimmed.substring(RESPONSE_AUTH_HEADER.length()).trim();
            String expected = computeResponse(this, true);
            if (!MessageDigest.isEqual(
                    actual.getBytes(StandardCharsets.US_ASCII),
                    expected.getBytes(StandardCharsets.US_ASCII))) {
                throw new VvmImapExceptions.InvalidResponseAuthException(
                        "server rspauth mismatch");
            }
        }

        public String createResponse() {
            String response = computeResponse(this, false);
            StringBuilder sb = new StringBuilder();
            if (useUtf8) {
                sb.append(DIGEST_CHARSET).append("=utf-8,");
            }
            appendQuoted(sb, DIGEST_USERNAME, username);
            sb.append(',');
            appendQuoted(sb, DIGEST_REALM, realm);
            sb.append(',');
            appendQuoted(sb, DIGEST_NONCE, nonce);
            sb.append(',');
            sb.append(DIGEST_NC).append('=').append(nc).append(',');
            appendQuoted(sb, DIGEST_CNONCE, cnonce);
            sb.append(',');
            appendQuoted(sb, DIGEST_URI, digestUri);
            sb.append(',');
            sb.append(DIGEST_RESPONSE).append('=').append(response).append(',');
            sb.append(DIGEST_QOP).append('=').append(qop);
            return sb.toString();
        }

        private static void appendQuoted(StringBuilder sb, String key, String value) {
            sb.append(key).append("=\"");
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\\' || c == '"') {
                    sb.append('\\');
                }
                sb.append(c);
            }
            sb.append('"');
        }
    }

    /** Computes RFC 2831 response hex digest (or rspauth digest when {@code isResponseAuth=true}). */
    public static String computeResponse(Data data, boolean isResponseAuth) {
        Charset credsCharset = data.useUtf8 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
        byte[] userRealmPass =
                (data.username + ":" + data.realm + ":" + data.password).getBytes(credsCharset);
        byte[] md5Urp = md5(userRealmPass);

        byte[] tailA1 = (":" + data.nonce + ":" + data.cnonce).getBytes(StandardCharsets.ISO_8859_1);
        byte[] a1 = new byte[md5Urp.length + tailA1.length];
        System.arraycopy(md5Urp, 0, a1, 0, md5Urp.length);
        System.arraycopy(tailA1, 0, a1, md5Urp.length, tailA1.length);

        String a2 = (isResponseAuth ? ":" : "AUTHENTICATE:") + data.digestUri;
        String ha1Hex = toHex(md5(a1));
        String ha2Hex = toHex(md5(a2.getBytes(StandardCharsets.ISO_8859_1)));

        String combined =
                ha1Hex
                        + ":"
                        + data.nonce
                        + ":"
                        + data.nc
                        + ":"
                        + data.cnonce
                        + ":"
                        + data.qop
                        + ":"
                        + ha2Hex;
        return toHex(md5(combined.getBytes(StandardCharsets.ISO_8859_1)));
    }

    private static byte[] md5(byte[] bytes) {
        try {
            return MessageDigest.getInstance("MD5").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("MD5 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }

    /**
     * Parses an RFC 2831 comma-separated challenge string safely.
     * Throws {@link IllegalArgumentException} on malformed syntax or missing nonce.
     */
    public static Map<String, String> parseDigestMessage(String message) {
        if (message == null || message.trim().isEmpty()) {
            throw new IllegalArgumentException("empty DIGEST-MD5 challenge");
        }
        Map<String, String> result = new DigestMessageParser(message).parse();
        if (result == null) {
            throw new IllegalArgumentException("malformed DIGEST-MD5 challenge");
        }
        String nonce = result.get(DIGEST_NONCE);
        if (nonce == null || nonce.isEmpty()) {
            throw new IllegalArgumentException("nonce missing from server DIGEST-MD5 challenge");
        }
        return Collections.unmodifiableMap(result);
    }

    private static final class DigestMessageParser {
        private final String message;
        private int position = 0;
        private final Map<String, String> result = new LinkedHashMap<>();

        DigestMessageParser(String message) {
            this.message = message;
        }

        Map<String, String> parse() {
            skipWhitespace();
            while (position < message.length()) {
                if (!parsePair()) {
                    return null;
                }
                skipWhitespace();
                if (position < message.length()) {
                    if (message.charAt(position) != ',') {
                        return null;
                    }
                    position++;
                    skipWhitespace();
                    if (position >= message.length()) {
                        return null; // trailing comma
                    }
                }
            }
            return result;
        }

        private void skipWhitespace() {
            while (position < message.length() && Character.isWhitespace(message.charAt(position))) {
                position++;
            }
        }

        private boolean parsePair() {
            int keyStart = position;
            while (position < message.length() && message.charAt(position) != '=') {
                position++;
            }
            if (position >= message.length() || position == keyStart) {
                return false;
            }
            String key = message.substring(keyStart, position).trim().toLowerCase(java.util.Locale.ROOT);
            if (key.isEmpty()) {
                return false;
            }
            position++; // consume '='
            if (position >= message.length()) {
                return false;
            }
            String value =
                    (message.charAt(position) == '"') ? parseQuotedValue() : parseUnquotedValue();
            if (value == null) {
                return false;
            }
            result.put(key, value);
            return true;
        }

        private String parseQuotedValue() {
            position++; // consume opening '"'
            StringBuilder sb = new StringBuilder();
            while (position < message.length()) {
                char c = message.charAt(position++);
                if (c == '\\') {
                    if (position >= message.length()) {
                        return null; // dangling escape
                    }
                    sb.append(message.charAt(position++));
                } else if (c == '"') {
                    return sb.toString();
                } else {
                    sb.append(c);
                }
            }
            return null; // unterminated quote
        }

        private String parseUnquotedValue() {
            StringBuilder sb = new StringBuilder();
            while (position < message.length()) {
                char c = message.charAt(position);
                if (c == ',') {
                    break;
                }
                if (c == '\\') {
                    position++;
                    if (position >= message.length()) {
                        return null;
                    }
                    sb.append(message.charAt(position++));
                } else {
                    sb.append(c);
                    position++;
                }
            }
            return sb.toString().trim();
        }
    }
}
