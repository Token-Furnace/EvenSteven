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
 * Modified for EvenSteven VVM prototype (2026): pure-JVM message builder with
 * TS.46 v2.0 input validation (no Android or SMS-sending dependencies).
 */
package org.evensteven.voicemail.omtp;

/**
 * Formats client-originated OMTP / GSMA TS.46 v2.0 SMS requests (sections 2.8.6-2.8.8).
 *
 * <p>This class ONLY formats strings; it never sends SMS.
 */
public final class OmtpRequestBuilder {
    private final String clientType;
    private final String protocolVersion;
    private final int applicationPort;
    private final String clientPrefix;

    public OmtpRequestBuilder(
            String clientType, String protocolVersion, int applicationPort, String clientPrefix) {
        if (clientType == null || clientType.length() > 30) {
            throw new IllegalArgumentException("ct must be at most 30 characters");
        }
        if (containsSeparator(clientType)) {
            throw new IllegalArgumentException("ct contains forbidden separator characters");
        }
        if (protocolVersion == null || !protocolVersion.matches("[1-9][0-9]")) {
            throw new IllegalArgumentException("pv must be 10..99");
        }
        if (applicationPort < 0 || applicationPort > 16999) {
            throw new IllegalArgumentException("pt must be 0 or 1..16999");
        }
        String prefix =
                (clientPrefix == null || clientPrefix.isEmpty())
                        ? OmtpConstants.DEFAULT_CLIENT_PREFIX
                        : clientPrefix;
        if (prefix.length() > 30 || prefix.indexOf(':') >= 0 || prefix.indexOf(';') >= 0) {
            throw new IllegalArgumentException("invalid clientPrefix");
        }
        this.clientType = clientType;
        this.protocolVersion = protocolVersion;
        this.applicationPort = applicationPort;
        this.clientPrefix = prefix;
    }

    /**
     * Activate SMS:
     * V1.1: {@code Activate:pv=<pv>;ct=<ct>}
     * V1.2/1.3: {@code Activate:pv=<pv>;ct=<ct>;pt=<pt>;<ClientPrefix>}
     */
    public String buildActivateRequest() {
        StringBuilder sb = new StringBuilder(OmtpConstants.ACTIVATE_REQUEST);
        appendPvAndCt(sb);
        if (!OmtpConstants.PROTOCOL_VERSION1_1.equals(protocolVersion)) {
            appendPortAndPrefix(sb);
        }
        return sb.toString();
    }

    /**
     * Deactivate SMS (all versions):
     * {@code Deactivate:pv=<pv>;ct=<ct>}
     */
    public String buildDeactivateRequest() {
        StringBuilder sb = new StringBuilder(OmtpConstants.DEACTIVATE_REQUEST);
        appendPvAndCt(sb);
        return sb.toString();
    }

    /**
     * Status SMS:
     * V1.1/1.2: {@code STATUS}
     * V1.3: {@code STATUS:pv=<pv>;ct=<ct>;pt=<pt>;<ClientPrefix>}
     */
    public String buildStatusRequest() {
        if (OmtpConstants.PROTOCOL_VERSION1_1.equals(protocolVersion)
                || OmtpConstants.PROTOCOL_VERSION1_2.equals(protocolVersion)) {
            return OmtpConstants.STATUS_REQUEST;
        }
        StringBuilder sb = new StringBuilder(OmtpConstants.STATUS_REQUEST);
        appendPvAndCt(sb);
        appendPortAndPrefix(sb);
        return sb.toString();
    }

    private void appendPvAndCt(StringBuilder sb) {
        sb.append(OmtpConstants.SMS_PREFIX_SEPARATOR)
                .append(OmtpConstants.PROTOCOL_VERSION)
                .append(OmtpConstants.SMS_KEY_VALUE_SEPARATOR)
                .append(protocolVersion)
                .append(OmtpConstants.SMS_FIELD_SEPARATOR)
                .append(OmtpConstants.CLIENT_TYPE)
                .append(OmtpConstants.SMS_KEY_VALUE_SEPARATOR)
                .append(clientType);
    }

    private void appendPortAndPrefix(StringBuilder sb) {
        sb.append(OmtpConstants.SMS_FIELD_SEPARATOR)
                .append(OmtpConstants.APPLICATION_PORT)
                .append(OmtpConstants.SMS_KEY_VALUE_SEPARATOR)
                .append(applicationPort)
                .append(OmtpConstants.SMS_FIELD_SEPARATOR)
                .append(clientPrefix);
    }

    private static boolean containsSeparator(String s) {
        return s.indexOf(';') >= 0
                || s.indexOf('=') >= 0
                || s.indexOf(':') >= 0
                || s.indexOf('\r') >= 0
                || s.indexOf('\n') >= 0;
    }
}
