package org.evensteven.voicemail.omtp;

import java.util.Locale;

/** Typed IMAP errors covering GSMA TS.46 v2.0 Table 5 and section 2.1.1. */
public final class VvmImapExceptions {
    private VvmImapExceptions() {}

    public enum AuthErrorCode {
        UNKNOWN_USER,
        UNKNOWN_CLIENT,
        INVALID_PASSWORD,
        MAILBOX_NOT_INITIALIZED,
        SERVICE_NOT_PROVISIONED,
        SERVICE_NOT_ACTIVATED,
        USER_IS_BLOCKED,
        APPLICATION_ERROR,
        OTHER_AUTH_ERROR
    }

    public static class ImapException extends Exception {
        public ImapException(String message) {
            super(message);
        }

        public ImapException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class AuthenticationException extends ImapException {
        public final AuthErrorCode code;

        public AuthenticationException(AuthErrorCode code, String serverText) {
            super("AUTH_FAILED[" + code + "]: " + serverText);
            this.code = code;
        }
    }

    public static final class InvalidResponseAuthException extends ImapException {
        public InvalidResponseAuthException(String message) {
            super(message);
        }
    }

    public static final class TlsRequiredException extends ImapException {
        public TlsRequiredException(String message) {
            super(message);
        }
    }

    public static final class ReservationFailedException extends ImapException {
        public ReservationFailedException(String message) {
            super(message);
        }
    }

    public static final class CommandNotAllowedException extends ImapException {
        public CommandNotAllowedException(String message) {
            super(message);
        }
    }

    public static final class ProtocolException extends ImapException {
        public ProtocolException(String message) {
            super(message);
        }
    }

    /** Maps a TS.46 v2.0 Table 5 {@code NO <text>} response text to a typed error code. */
    public static AuthErrorCode mapTable5Error(String serverResponseText) {
        if (serverResponseText == null) {
            return AuthErrorCode.OTHER_AUTH_ERROR;
        }
        String normalized = serverResponseText.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains(OmtpConstants.NO_UNKNOWN_USER)) {
            return AuthErrorCode.UNKNOWN_USER;
        }
        if (normalized.contains(OmtpConstants.NO_UNKNOWN_CLIENT)) {
            return AuthErrorCode.UNKNOWN_CLIENT;
        }
        if (normalized.contains(OmtpConstants.NO_INVALID_PASSWORD)) {
            return AuthErrorCode.INVALID_PASSWORD;
        }
        if (normalized.contains(OmtpConstants.NO_MAILBOX_NOT_INITIALIZED)) {
            return AuthErrorCode.MAILBOX_NOT_INITIALIZED;
        }
        if (normalized.contains(OmtpConstants.NO_SERVICE_IS_NOT_PROVISIONED)) {
            return AuthErrorCode.SERVICE_NOT_PROVISIONED;
        }
        if (normalized.contains(OmtpConstants.NO_SERVICE_IS_NOT_ACTIVATED)) {
            return AuthErrorCode.SERVICE_NOT_ACTIVATED;
        }
        if (normalized.contains(OmtpConstants.NO_USER_IS_BLOCKED)) {
            return AuthErrorCode.USER_IS_BLOCKED;
        }
        if (normalized.contains(OmtpConstants.NO_APPLICATION_ERROR)) {
            return AuthErrorCode.APPLICATION_ERROR;
        }
        return AuthErrorCode.OTHER_AUTH_ERROR;
    }
}
