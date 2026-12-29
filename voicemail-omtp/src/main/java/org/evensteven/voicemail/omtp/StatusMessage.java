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
 * redacted sensitive fields in toString(), added TS.46 v2.0 fields and srv/port parsers.
 */
package org.evensteven.voicemail.omtp;

import java.util.Map;

/**
 * Structured representation of an OMTP / TS.46 STATUS SMS.
 *
 * <p>Sensitive fields (passwords, usernames, phone numbers, subscription URL) are redacted in
 * {@link #toString()}.
 */
public final class StatusMessage {
    private final String provisioningStatus;
    private final String statusReturnCode;
    private final String subscriptionUrl;
    private final String serverAddress;
    private final String tuiAccessNumber;
    private final String clientSmsDestinationNumber;
    private final String imapPort;
    private final String imapUserName;
    private final String imapPassword;
    private final String smtpPort;
    private final String smtpUserName;
    private final String smtpPassword;
    private final String tuiPasswordLength;
    private final String languages;
    private final String maxGreetingLength;
    private final String maxVsLength;
    private final String pinMustReset;
    private final String greetingMustReset;

    public StatusMessage(Map<String, String> fields) {
        provisioningStatus = unquote(getString(fields, OmtpConstants.PROVISIONING_STATUS));
        statusReturnCode = unquote(getString(fields, OmtpConstants.RETURN_CODE));
        subscriptionUrl = getString(fields, OmtpConstants.SUBSCRIPTION_URL);
        serverAddress = getString(fields, OmtpConstants.SERVER_ADDRESS);
        tuiAccessNumber = getString(fields, OmtpConstants.TUI_ACCESS_NUMBER);
        clientSmsDestinationNumber =
                getString(fields, OmtpConstants.CLIENT_SMS_DESTINATION_NUMBER);
        imapPort = getString(fields, OmtpConstants.IMAP_PORT);
        imapUserName = getString(fields, OmtpConstants.IMAP_USER_NAME);
        imapPassword = getString(fields, OmtpConstants.IMAP_PASSWORD);
        smtpPort = getString(fields, OmtpConstants.SMTP_PORT);
        smtpUserName = getString(fields, OmtpConstants.SMTP_USER_NAME);
        smtpPassword = getString(fields, OmtpConstants.SMTP_PASSWORD);
        tuiPasswordLength = getString(fields, OmtpConstants.TUI_PASSWORD_LENGTH);
        languages = getString(fields, OmtpConstants.LANGUAGES);
        maxGreetingLength = getString(fields, OmtpConstants.MAX_GREETING_LENGTH);
        maxVsLength = getString(fields, OmtpConstants.MAX_VS_LENGTH);
        pinMustReset = getString(fields, OmtpConstants.PIN_MUST_RESET);
        greetingMustReset = getString(fields, OmtpConstants.GREETING_MUST_RESET);
    }

    private static String unquote(String string) {
        if (string.length() >= 2 && string.startsWith("\"") && string.endsWith("\"")) {
            return string.substring(1, string.length() - 1);
        }
        return string;
    }

    private static String getString(Map<String, String> fields, String key) {
        if (fields == null) {
            return "";
        }
        String value = fields.get(key);
        return value == null ? "" : value;
    }

    public String getProvisioningStatus() {
        return provisioningStatus;
    }

    public String getReturnCode() {
        return statusReturnCode;
    }

    public String getSubscriptionUrl() {
        return subscriptionUrl;
    }

    public String getServerAddress() {
        return serverAddress;
    }

    /**
     * Extracts the host/IP from TS.46 v2.0 {@code srv} values:
     * {@code 1:<IP address>} or {@code 2:<FQDN>}, or a bare hostname/IP sent by some carriers.
     * Returns {@code ""} if empty or malformed (e.g. {@code 1:} with no host).
     */
    public String getParsedServerHost() {
        if (serverAddress.isEmpty()) {
            return "";
        }
        if (serverAddress.startsWith("1:") || serverAddress.startsWith("2:")) {
            return serverAddress.length() > 2 ? serverAddress.substring(2).trim() : "";
        }
        return serverAddress.trim();
    }

    public String getTuiAccessNumber() {
        return tuiAccessNumber;
    }

    public String getClientSmsDestinationNumber() {
        return clientSmsDestinationNumber;
    }

    public String getImapPort() {
        return imapPort;
    }

    /** Returns the validated IMAP port (1..65535), or -1 if missing or invalid. */
    public int getImapPortInt() {
        if (imapPort.isEmpty()) {
            return -1;
        }
        try {
            int p = Integer.parseInt(imapPort);
            return (p >= 1 && p <= 65535) ? p : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public String getImapUserName() {
        return imapUserName;
    }

    public String getImapPassword() {
        return imapPassword;
    }

    public String getSmtpPort() {
        return smtpPort;
    }

    public String getSmtpUserName() {
        return smtpUserName;
    }

    public String getSmtpPassword() {
        return smtpPassword;
    }

    public String getTuiPasswordLength() {
        return tuiPasswordLength;
    }

    public String getLanguages() {
        return languages;
    }

    public String getMaxGreetingLength() {
        return maxGreetingLength;
    }

    public String getMaxVsLength() {
        return maxVsLength;
    }

    public String getPinMustReset() {
        return pinMustReset;
    }

    public String getGreetingMustReset() {
        return greetingMustReset;
    }

    public boolean hasValidImapCredentials() {
        return !getParsedServerHost().isEmpty()
                && getImapPortInt() > 0
                && !imapUserName.isEmpty()
                && !imapPassword.isEmpty();
    }

    @Override
    public String toString() {
        return "StatusMessage[st="
                + provisioningStatus
                + ", rc="
                + statusReturnCode
                + ", hasSubscriptionUrl="
                + !subscriptionUrl.isEmpty()
                + ", srv="
                + serverAddress
                + ", ipt="
                + imapPort
                + ", u="
                + OmtpConstants.redact(imapUserName)
                + ", pw="
                + OmtpConstants.redact(imapPassword)
                + ", tui="
                + OmtpConstants.redact(tuiAccessNumber)
                + ", dn="
                + OmtpConstants.redact(clientSmsDestinationNumber)
                + ", spt="
                + smtpPort
                + ", smtp_u="
                + OmtpConstants.redact(smtpUserName)
                + ", smtp_pw="
                + OmtpConstants.redact(smtpPassword)
                + ", pw_len="
                + tuiPasswordLength
                + ", lang="
                + languages
                + ", pm="
                + pinMustReset
                + ", gm="
                + greetingMustReset
                + "]";
    }
}
