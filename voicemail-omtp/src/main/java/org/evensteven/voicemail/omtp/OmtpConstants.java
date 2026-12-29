/*
 * Copyright (C) 2015 The Android Open Source Project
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
 * limitations under the License
 *
 * Modified for EvenSteven VVM prototype (2026): removed Android dependencies,
 * repackaged under org.evensteven.voicemail.omtp, added GSMA TS.46 v2.0 constants.
 */
package org.evensteven.voicemail.omtp;

import java.util.Set;

/**
 * OMTP / GSMA TS.46 v2.0 protocol constants.
 *
 * <p>Adapted from AOSP Dialer OmtpConstants.java with additional constants from
 * GSMA TS.46 v2.0 sections 2.1.1, 2.1.3, 2.7 and 2.8.
 */
public final class OmtpConstants {
    private OmtpConstants() {}

    public static final String DEFAULT_CLIENT_PREFIX = "//VVM";
    public static final String SMS_FIELD_SEPARATOR = ";";
    public static final String SMS_KEY_VALUE_SEPARATOR = "=";
    public static final String SMS_PREFIX_SEPARATOR = ":";

    public static final String SYNC_SMS_PREFIX = "SYNC";
    public static final String STATUS_SMS_PREFIX = "STATUS";

    // Date format designated by the OMTP / TS.46 spec.
    public static final String DATE_TIME_FORMAT = "dd/MM/yyyy HH:mm Z";

    /** OMTP protocol versions. */
    public static final String PROTOCOL_VERSION1_1 = "11";
    public static final String PROTOCOL_VERSION1_2 = "12";
    public static final String PROTOCOL_VERSION1_3 = "13";

    ///////////////////////// Client/Mobile originated SMS //////////////////////

    public static final String ACTIVATE_REQUEST = "Activate";
    public static final String DEACTIVATE_REQUEST = "Deactivate";
    public static final String STATUS_REQUEST = "STATUS";

    public static final String CLIENT_TYPE = "ct";
    public static final String APPLICATION_PORT = "pt";
    public static final String PROTOCOL_VERSION = "pv";

    //////////////////////////////// Sync SMS fields ////////////////////////////

    public static final String SYNC_TRIGGER_EVENT = "ev";
    public static final String MESSAGE_UID = "id";
    public static final String MESSAGE_LENGTH = "l";
    public static final String NUM_MESSAGE_COUNT = "c";
    public static final String CONTENT_TYPE = "t";
    public static final String SENDER = "s";
    public static final String TIME = "dt";

    public static final String NEW_MESSAGE = "NM";
    public static final String MAILBOX_UPDATE = "MBU";
    public static final String GREETINGS_UPDATE = "GU";

    public static final Set<String> SYNC_TRIGGER_EVENT_VALUES =
            Set.of(NEW_MESSAGE, MAILBOX_UPDATE, GREETINGS_UPDATE);

    public static final String VOICE = "v";
    public static final String VIDEO = "o";
    public static final String FAX = "f";
    public static final String INFOTAINMENT = "i";
    public static final String ECC = "e";

    public static final Set<String> CONTENT_TYPE_VALUES =
            Set.of(VOICE, VIDEO, FAX, INFOTAINMENT, ECC);

    ////////////////////////////// Status SMS fields ////////////////////////////

    public static final String PROVISIONING_STATUS = "st";
    public static final String RETURN_CODE = "rc";
    public static final String SUBSCRIPTION_URL = "rs";
    public static final String SERVER_ADDRESS = "srv";
    public static final String TUI_ACCESS_NUMBER = "tui";
    public static final String TUI_PASSWORD_LENGTH = "pw_len";
    public static final String CLIENT_SMS_DESTINATION_NUMBER = "dn";
    public static final String IMAP_PORT = "ipt";
    public static final String IMAP_USER_NAME = "u";
    public static final String IMAP_PASSWORD = "pw";
    public static final String SMTP_PORT = "spt";
    public static final String SMTP_USER_NAME = "smtp_u";
    public static final String SMTP_PASSWORD = "smtp_pw";

    // Additional TS.46 v2.0 section 2.8.4.2 STATUS fields
    public static final String LANGUAGES = "lang";
    public static final String MAX_GREETING_LENGTH = "g_len";
    public static final String MAX_VS_LENGTH = "vs_len";
    public static final String PIN_MUST_RESET = "pm";
    public static final String GREETING_MUST_RESET = "gm";
    public static final String TRANSCRIPTION_CAPABILITIES = "vtc";
    public static final String TRANSCRIPTION_TYPE = "vt";

    // Provisioning status values (TS.46 v2.0 Table 9 & section 2.8.4.2)
    public static final String SUBSCRIBER_NEW = "N";
    public static final String SUBSCRIBER_READY = "R";
    public static final String SUBSCRIBER_PROVISIONED = "P";
    public static final String SUBSCRIBER_UNKNOWN = "U";
    public static final String SUBSCRIBER_BLOCKED = "B";

    public static final Set<String> PROVISIONING_STATUS_VALUES =
            Set.of(
                    SUBSCRIBER_NEW,
                    SUBSCRIBER_READY,
                    SUBSCRIBER_PROVISIONED,
                    SUBSCRIBER_UNKNOWN,
                    SUBSCRIBER_BLOCKED);

    // Return code values (TS.46 v2.0 section 2.8.4.2)
    public static final String SUCCESS = "0";
    public static final String SYSTEM_ERROR = "1";
    public static final String SUBSCRIBER_ERROR = "2";
    public static final String MAILBOX_UNKNOWN = "3";
    public static final String VVM_NOT_ACTIVATED = "4";
    public static final String VVM_NOT_PROVISIONED = "5";
    public static final String VVM_CLIENT_UNKNOWN = "6";
    public static final String VVM_MAILBOX_NOT_INITIALIZED = "7";

    public static final Set<String> RETURN_CODE_VALUES =
            Set.of(
                    SUCCESS,
                    SYSTEM_ERROR,
                    SUBSCRIBER_ERROR,
                    MAILBOX_UNKNOWN,
                    VVM_NOT_ACTIVATED,
                    VVM_NOT_PROVISIONED,
                    VVM_CLIENT_UNKNOWN,
                    VVM_MAILBOX_NOT_INITIALIZED);

    // Alternative / VVM3 SMS forms
    public static final String ALTERNATIVE_MAILBOX_UPDATE = "MBOXUPDATE";
    public static final String ALTERNATIVE_NUM_MESSAGE_COUNT = "m";
    public static final String ALTERNATIVE_UNRECOGNIZED = "UNRECOGNIZED";
    public static final String ALTERNATIVE_UNRECOGNIZED_CMD = "cmd";

    // IMAP command extensions (OMTP 1.3 / TS.46)
    public static final String IMAP_CHANGE_TUI_PWD_FORMAT = "XCHANGE_TUI_PWD PWD=%1$s OLD_PWD=%2$s";
    public static final String IMAP_CHANGE_VM_LANG_FORMAT = "XCHANGE_VM_LANG LANG=%1$s";
    public static final String IMAP_CLOSE_NUT = "XCLOSE_NUT";
    public static final String VVM3_CLOSE_NUT = "CLOSE_NUT";

    // TS.46 v2.0 section 2.1.1.2 Table 5 AUTHENTICATE error texts (lowercased for matching)
    public static final String NO_UNKNOWN_USER = "unknown user";
    public static final String NO_UNKNOWN_CLIENT = "unknown client";
    public static final String NO_INVALID_PASSWORD = "invalid password";
    public static final String NO_MAILBOX_NOT_INITIALIZED = "mailbox not initialized";
    public static final String NO_SERVICE_IS_NOT_PROVISIONED = "service is not provisioned";
    public static final String NO_SERVICE_IS_NOT_ACTIVATED = "service is not activated";
    public static final String NO_USER_IS_BLOCKED = "user is blocked";
    public static final String NO_APPLICATION_ERROR = "application error";

    // Other TS.46 v2.0 IMAP error responses
    public static final String NO_COMMAND_NOT_ALLOWED = "command not allowed";
    public static final String NO_RESERVATION_FAILED = "reservation failed";

    // TS.46 v2.0 section 2.1.1.9 Table 7 METADATA
    public static final String METADATA_ACCEPT_KEY = "/private/VVM/Accept";
    public static final String DEFAULT_ACCEPT_AUDIO = "audio/amr,audio/amr-wb,audio/wav";

    // TS.46 v2.0 section 2.1.1.12 supported IMAP flags
    public static final String FLAG_SEEN = "\\Seen";
    public static final String FLAG_DELETED = "\\Deleted";
    public static final String FLAG_GREETING_ON = "$CNS-Greeting-On";
    public static final Set<String> ALLOWED_CLIENT_IMAP_FLAGS =
            Set.of(FLAG_SEEN, FLAG_DELETED, FLAG_GREETING_ON);

    // TS.46 v2.0 section 2.1.3 Table 8 audio MIME types
    public static final Set<String> SUPPORTED_AUDIO_MIME_TYPES =
            Set.of("audio/amr", "audio/amr-wb", "audio/wav", "audio/x-wav", "audio/wave");

    public static final Set<String> UNSUPPORTED_AUDIO_MIME_TYPES =
            Set.of("audio/qcelp", "audio/evrc", "audio");

    /** Builds a sanitized OMTP client type string (ct), max 30 chars per TS.46 v2.0 section 2.8.6. */
    public static String formatClientType(String manufacturer, String model, String release) {
        String m = truncate(sanitizeField(manufacturer), 12);
        String v = truncate(sanitizeField(release), 8);
        String mod = truncate(sanitizeField(model), Math.max(0, 28 - m.length() - v.length()));
        return m + "." + mod + "." + v;
    }

    private static String sanitizeField(String value) {
        if (value == null) {
            return "unknown";
        }
        return value.replace('=', '_')
                .replace(';', '_')
                .replace('.', '_')
                .replace(' ', '_')
                .replace('\r', '_')
                .replace('\n', '_');
    }

    private static String truncate(String s, int maxLen) {
        if (maxLen <= 0 || s.isEmpty()) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    public static String redact(String value) {
        if (value == null || value.isEmpty()) {
            return "<empty>";
        }
        return "[REDACTED]";
    }
}
