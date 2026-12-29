package org.evensteven.voicemail.omtp;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.evensteven.voicemail.omtp.VvmImapExceptions.AuthErrorCode;
import org.evensteven.voicemail.omtp.VvmImapExceptions.AuthenticationException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.CommandNotAllowedException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.ImapException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.ProtocolException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.ReservationFailedException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.TlsRequiredException;
import org.evensteven.voicemail.omtp.VvmMimeParser.ParsedVoicemail;

/**
 * Pure-JVM GSMA TS.46 v2.0 IMAP4rev1 sync client.
 *
 * <p>Implements:
 * <ul>
 *   <li>{@code CAPABILITY} before and after {@code STARTTLS}
 *   <li>{@code STARTTLS} upgrade with configurable TLS policy (fails closed on {@link TlsPolicy#REQUIRE_TLS})
 *   <li>{@code AUTHENTICATE DIGEST-MD5} (RFC 2831) with constant-time {@code rspauth} verification
 *   <li>TS.46 Table 5 authentication error mapping
 *   <li>{@code SETMETADATA "" (/private/VVM/Accept "...")} (tolerates legacy {@code BAD})
 *   <li>{@code SELECT INBOX} (read-write) and {@code EXAMINE INBOX} (read-only listing), {@code UID SEARCH ALL}, {@code UID FETCH <uid> (FLAGS INTERNALDATE BODY.PEEK[])}
 *   <li>{@code UID STORE} restricted strictly to TS.46-allowed flags ({@code \Seen}, {@code \Deleted},
 *       {@code $CNS-Greeting-On}) and {@code EXPUNGE}
 *   <li>{@code XCLOSE_NUT} / {@code CLOSE_NUT} and clean {@code LOGOUT}
 * </ul>
 *
 * <p>Never logs passwords, usernames or raw SASL base64 blobs.
 */
public final class VvmImapClient implements Closeable {

    public enum TlsPolicy {
        /** Require STARTTLS upgrade; abort if server does not advertise STARTTLS. */
        REQUIRE_TLS,
        /** Upgrade via STARTTLS if advertised; otherwise continue cleartext (carrier-only fallback). */
        STARTTLS_IF_OFFERED,
        /** Implicit TLS from socket open (e.g. port 993). */
        IMPLICIT_TLS
    }

    public static final class Config {
        public final String host;
        public final int port;
        public final String username;
        public final String password;
        public final TlsPolicy tlsPolicy;
        public final SSLSocketFactory sslSocketFactory;
        public final int connectTimeoutMs;
        public final int readTimeoutMs;
        public final String acceptAudioTypes;
        public final Consumer<String> logger;

        public Config(
                String host,
                int port,
                String username,
                String password,
                TlsPolicy tlsPolicy,
                SSLSocketFactory sslSocketFactory,
                int connectTimeoutMs,
                int readTimeoutMs,
                String acceptAudioTypes,
                Consumer<String> logger) {
            this.host = host;
            this.port = port;
            this.username = username;
            this.password = password;
            this.tlsPolicy = tlsPolicy == null ? TlsPolicy.REQUIRE_TLS : tlsPolicy;
            this.sslSocketFactory =
                    sslSocketFactory == null
                            ? (SSLSocketFactory) SSLSocketFactory.getDefault()
                            : sslSocketFactory;
            this.connectTimeoutMs = connectTimeoutMs <= 0 ? 10_000 : connectTimeoutMs;
            this.readTimeoutMs = readTimeoutMs <= 0 ? 10_000 : readTimeoutMs;
            this.acceptAudioTypes =
                    acceptAudioTypes == null || acceptAudioTypes.isEmpty()
                            ? OmtpConstants.DEFAULT_ACCEPT_AUDIO
                            : acceptAudioTypes;
            this.logger = logger == null ? s -> {} : logger;
        }
    }

    public record FetchedMessage(
            long uid, Set<String> flags, String internalDate, ParsedVoicemail voicemail) {}

    /** Opens the plain TCP socket, so that the caller chooses the network (cellular or default). */
    @FunctionalInterface
    public interface SocketOpener {
        Socket open(String host, int port, int timeoutMs) throws IOException;
    }

    /** SELECT result: a changed UIDVALIDITY makes every stored UID meaningless (RFC 3501 section 2.3.1.1). */
    public static final long UID_VALIDITY_UNKNOWN = -1;

    private static final SocketOpener DEFAULT_OPENER =
            (host, port, timeoutMs) -> {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, port), timeoutMs);
                return s;
            };

    /** Upper bound for one server literal; a voicemail is far smaller. */
    private static final int MAX_LITERAL_BYTES = 20 * 1024 * 1024;

    private static final class ImapLine {
        final String line;
        final byte[] literal;

        ImapLine(String line, byte[] literal) {
            this.line = line;
            this.literal = literal;
        }
    }

    // RFC 3501 section 9 allows 32 bits (nz-number); one TELUS server sends eleven digits.
    private static final Pattern UID_VALIDITY =
            Pattern.compile("\\[UIDVALIDITY (\\d{1,18})\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern FETCH_UID =
            Pattern.compile("^\\* \\d+ FETCH \\(.*?\\bUID (\\d{1,10})\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern MESSAGE_ID =
            Pattern.compile("^Message-ID:\\s*(\\S.*?)\\s*$", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

    private static final int LOGOUT_TIMEOUT_MS = 2_000;

    private final Config config;
    private final SocketOpener opener;
    private final AtomicInteger tagCounter = new AtomicInteger(0);
    private Socket socket;
    private BufferedInputStream in;
    private OutputStream out;
    private final Set<String> capabilities = new LinkedHashSet<>();
    private boolean tlsActive = false;
    private boolean authenticated = false;
    private boolean metadataAccepted = false;

    public VvmImapClient(Config config) {
        this(config, DEFAULT_OPENER);
    }

    public VvmImapClient(Config config, SocketOpener opener) {
        this.config = config;
        this.opener = opener;
    }

    public Set<String> getCapabilities() {
        return Collections.unmodifiableSet(capabilities);
    }

    public boolean isTlsActive() {
        return tlsActive;
    }

    public boolean isAuthenticated() {
        return authenticated;
    }

    public boolean wasMetadataAccepted() {
        return metadataAccepted;
    }

    /** Connects, negotiates STARTTLS per policy, authenticates via DIGEST-MD5, sends SETMETADATA. */
    public void connectAndAuthenticate() throws IOException, ImapException {
        if (config.tlsPolicy == TlsPolicy.IMPLICIT_TLS) {
            Socket raw = opener.open(config.host, config.port, config.connectTimeoutMs);
            raw.setSoTimeout(config.readTimeoutMs);
            SSLSocket ssl =
                    (SSLSocket)
                            config.sslSocketFactory.createSocket(
                                    raw, config.host, config.port, true);
            ssl.setUseClientMode(true);
            verifyServerName(ssl);
            ssl.startHandshake();
            attachSocket(ssl);
            tlsActive = true;
        } else {
            Socket raw = opener.open(config.host, config.port, config.connectTimeoutMs);
            raw.setSoTimeout(config.readTimeoutMs);
            attachSocket(raw);
            tlsActive = false;
        }

        // Read initial greeting: * OK ...
        ImapLine greeting = readImapLine();
        if (!greeting.line.startsWith("* OK")) {
            throw new ProtocolException("invalid IMAP greeting: " + greeting.line);
        }

        refreshCapabilities();

        if (!tlsActive && config.tlsPolicy != TlsPolicy.IMPLICIT_TLS) {
            if (capabilities.contains("STARTTLS")) {
                upgradeStartTls();
                refreshCapabilities();
            } else if (config.tlsPolicy == TlsPolicy.REQUIRE_TLS) {
                throw new TlsRequiredException("server does not advertise STARTTLS");
            }
        }

        authenticateDigestMd5();
        authenticated = true;

        // TS.46 v2.0 section 2.1.1.9 Table 7: announce supported audio MIME types right after auth.
        if (capabilities.contains("METADATA")) {
            sendAcceptMetadata();
        }
    }

    private void attachSocket(Socket s) throws IOException {
        this.socket = s;
        this.in = new BufferedInputStream(s.getInputStream());
        this.out = s.getOutputStream();
    }

    /** RFC 6125 section 6: the certificate must name the server we asked for. */
    private static void verifyServerName(SSLSocket ssl) {
        SSLParameters parameters = ssl.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        ssl.setSSLParameters(parameters);
    }

    private void upgradeStartTls() throws IOException, ImapException {
        String tag = nextTag();
        sendLine(tag + " STARTTLS", false);
        List<ImapLine> resp = readUntilTagged(tag);
        ensureOk(resp.get(resp.size() - 1).line, "STARTTLS");

        SSLSocket ssl =
                (SSLSocket)
                        config.sslSocketFactory.createSocket(
                                socket, config.host, config.port, true);
        ssl.setUseClientMode(true);
        verifyServerName(ssl);
        ssl.startHandshake();
        attachSocket(ssl);
        tlsActive = true;
        config.logger.accept("TLS upgrade complete");
    }

    private void refreshCapabilities() throws IOException, ImapException {
        capabilities.clear();
        String tag = nextTag();
        sendLine(tag + " CAPABILITY", false);
        List<ImapLine> lines = readUntilTagged(tag);
        for (ImapLine l : lines) {
            if (l.line.toUpperCase(Locale.ROOT).startsWith("* CAPABILITY ")) {
                String[] parts = l.line.substring("* CAPABILITY ".length()).trim().split("\\s+");
                for (String p : parts) {
                    if (!p.isEmpty()) {
                        capabilities.add(p.toUpperCase(Locale.ROOT));
                    }
                }
            }
        }
        ensureOk(lines.get(lines.size() - 1).line, "CAPABILITY");
        config.logger.accept("Capabilities: " + capabilities);
    }

    private void authenticateDigestMd5() throws IOException, ImapException {
        // TS.46 section 2.1.1.2 makes DIGEST-MD5 the only login method. Some carrier servers
        // (seen: Courier-IMAP) accept it without listing AUTH=DIGEST-MD5, so a missing entry alone
        // is no reason to stop; a server that lists other mechanisms but not this one is.
        boolean listsOtherMechanisms =
                capabilities.stream().anyMatch(c -> c.startsWith("AUTH="));
        if (!capabilities.contains("AUTH=DIGEST-MD5")
                && (listsOtherMechanisms || capabilities.contains("LOGINDISABLED"))) {
            throw new AuthenticationException(
                    AuthErrorCode.OTHER_AUTH_ERROR,
                    capabilities.contains("LOGINDISABLED")
                            ? "DIGEST-MD5 missing and LOGIN disabled"
                            : "server does not advertise AUTH=DIGEST-MD5");
        }

        String tag = nextTag();
        sendLine(tag + " AUTHENTICATE DIGEST-MD5", false);

        ImapLine challengeLine = readImapLine();
        if (challengeLine.line.startsWith(tag + " ")) {
            throwAuthError(challengeLine.line);
        }
        if (!challengeLine.line.startsWith("+ ")) {
            throw new ProtocolException("expected DIGEST-MD5 challenge continuation");
        }
        String challengeB64 = challengeLine.line.substring(2).trim();
        String decodedChallenge =
                new String(Base64.getDecoder().decode(challengeB64), StandardCharsets.ISO_8859_1);
        Map<String, String> challenge;
        try {
            challenge = DigestMd5Utils.parseDigestMessage(decodedChallenge);
        } catch (IllegalArgumentException e) {
            throw new ProtocolException("invalid DIGEST-MD5 challenge: " + e.getMessage());
        }

        DigestMd5Utils.Data digestData;
        try {
            digestData =
                    DigestMd5Utils.Data.fromChallenge(
                            config.username, config.password, config.host, challenge);
        } catch (IllegalArgumentException e) {
            throw new ProtocolException("cannot satisfy DIGEST-MD5 challenge: " + e.getMessage());
        }

        String clientResponse = digestData.createResponse();
        sendLine(
                Base64.getEncoder()
                        .encodeToString(clientResponse.getBytes(StandardCharsets.UTF_8)),
                true);

        ImapLine serverAuthLine = readImapLine();
        if (serverAuthLine.line.startsWith(tag + " ")) {
            throwAuthError(serverAuthLine.line);
        }
        if (!serverAuthLine.line.startsWith("+ ")) {
            throw new ProtocolException("expected rspauth continuation from server");
        }
        String rspAuthB64 = serverAuthLine.line.substring(2).trim();
        String decodedRspAuth =
                new String(Base64.getDecoder().decode(rspAuthB64), StandardCharsets.ISO_8859_1);
        digestData.verifyResponseAuth(decodedRspAuth);

        // Acknowledge server mutual auth with empty line.
        sendLine("", true);

        List<ImapLine> finalLines = readUntilTagged(tag);
        String finalLine = finalLines.get(finalLines.size() - 1).line;
        if (!isTaggedOk(finalLine)) {
            throwAuthError(finalLine);
        }
        config.logger.accept("DIGEST-MD5 authentication succeeded (mutual rspauth verified)");
    }

    private void throwAuthError(String taggedLine) throws AuthenticationException {
        String text = stripTagAndStatus(taggedLine);
        AuthErrorCode code = VvmImapExceptions.mapTable5Error(text);
        throw new AuthenticationException(code, text);
    }

    private void sendAcceptMetadata() throws IOException, ImapException {
        String tag = nextTag();
        String cmd =
                tag
                        + " SETMETADATA \"\" ("
                        + OmtpConstants.METADATA_ACCEPT_KEY
                        + " \""
                        + config.acceptAudioTypes
                        + "\")";
        sendLine(cmd, false);
        List<ImapLine> lines = readUntilTagged(tag);
        String last = lines.get(lines.size() - 1).line;
        if (isTaggedOk(last)) {
            metadataAccepted = true;
            return;
        }
        String lower = last.toLowerCase(Locale.ROOT);
        if (lower.contains("unrecognized imap4 command") || lower.contains("not implemented")) {
            // Backward compatibility per TS.46 v2.0 section 2.1.1.9.
            metadataAccepted = false;
            config.logger.accept("Server does not recognize SETMETADATA; continuing");
            return;
        }
        ensureOk(last, "SETMETADATA");
    }

    /** Selects the inbox and returns its UIDVALIDITY, or {@link #UID_VALIDITY_UNKNOWN}. */
    public long selectInbox() throws IOException, ImapException {
        String tag = nextTag();
        sendLine(tag + " SELECT INBOX", false);
        List<ImapLine> lines = readUntilTagged(tag);
        ensureOk(lines.get(lines.size() - 1).line, "SELECT INBOX");
        for (ImapLine l : lines) {
            Matcher m = UID_VALIDITY.matcher(l.line);
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
        }
        return UID_VALIDITY_UNKNOWN;
    }

    /**
     * Opens the inbox read-only and returns its UIDVALIDITY, or {@link #UID_VALIDITY_UNKNOWN}. The
     * read-only mailbox rejects STORE/EXPUNGE server-side, so a listing that must not touch the
     * mailbox cannot mutate it even by mistake.
     */
    public long examineInbox() throws IOException, ImapException {
        String tag = nextTag();
        sendLine(tag + " EXAMINE INBOX", false);
        List<ImapLine> lines = readUntilTagged(tag);
        ensureOk(lines.get(lines.size() - 1).line, "EXAMINE INBOX");
        for (ImapLine l : lines) {
            Matcher m = UID_VALIDITY.matcher(l.line);
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
        }
        return UID_VALIDITY_UNKNOWN;
    }

    /**
     * Flags of every message that is not deleted, by UID. Unknown flags are kept as they are:
     * servers may define their own (RFC 3501 section 2.3.2).
     */
    public Map<Long, Set<String>> listFlags() throws IOException, ImapException {
        String tag = nextTag();
        sendLine(tag + " UID FETCH 1:* (UID FLAGS)", false);
        List<ImapLine> lines = readUntilTagged(tag);
        ensureOk(lines.get(lines.size() - 1).line, "UID FETCH FLAGS");
        Map<Long, Set<String>> result = new LinkedHashMap<>();
        for (ImapLine l : lines) {
            Matcher m = FETCH_UID.matcher(l.line);
            if (!m.find()) {
                continue;
            }
            Set<String> flags = new LinkedHashSet<>();
            parseFlags(l.line, flags);
            if (!hasFlag(flags, OmtpConstants.FLAG_DELETED)) {
                result.put(Long.parseLong(m.group(1)), flags);
            }
        }
        return result;
    }

    /** What tells one message from another without fetching its recording. Either may be empty. */
    public record Arrival(String internalDate, String messageId) {}

    /**
     * Lists every message's INTERNALDATE and Message-ID, for finding saved messages again after the
     * mailbox moved to another server or was renumbered. RFC 5322 section 3.6.4: the Message-ID
     * "provides a unique message identifier that refers to a particular version of a particular
     * message". TELUS keeps it on both of its servers, while INTERNALDATE can differ by a second.
     */
    public Map<Long, Arrival> listArrivals() throws IOException, ImapException {
        String tag = nextTag();
        sendLine(tag + " UID FETCH 1:* (UID INTERNALDATE BODY.PEEK[HEADER.FIELDS (MESSAGE-ID)])", false);
        List<ImapLine> lines = readUntilTagged(tag);
        ensureOk(lines.get(lines.size() - 1).line, "UID FETCH MESSAGE-ID");
        Map<Long, Arrival> result = new LinkedHashMap<>();
        for (ImapLine l : lines) {
            Matcher uid = FETCH_UID.matcher(l.line);
            if (!uid.find()) continue;
            String header = l.literal == null ? "" : new String(l.literal, StandardCharsets.US_ASCII);
            // RFC 5322 section 2.2.3: a long header line may be folded before white space.
            Matcher id = MESSAGE_ID.matcher(header.replaceAll("\\r?\\n(?=[ \\t])", ""));
            result.put(Long.parseLong(uid.group(1)), new Arrival(parseInternalDate(l.line), id.find() ? id.group(1) : ""));
        }
        return result;
    }

    /** Flag names are compared without regard to case (RFC 3501 section 9, note 1). */
    public static boolean hasFlag(Set<String> flags, String wanted) {
        return flags.stream().anyMatch(f -> f.equalsIgnoreCase(wanted));
    }

    /** Returns all message UIDs via {@code UID SEARCH ALL} (no BODY/LARGER/SMALLER/TEXT). */
    public List<Long> listAllUids() throws IOException, ImapException {
        String tag = nextTag();
        sendLine(tag + " UID SEARCH ALL", false);
        List<ImapLine> lines = readUntilTagged(tag);
        List<Long> uids = new ArrayList<>();
        for (ImapLine l : lines) {
            if (l.line.toUpperCase(Locale.ROOT).startsWith("* SEARCH")) {
                String rest = l.line.substring("* SEARCH".length()).trim();
                if (!rest.isEmpty()) {
                    for (String tok : rest.split("\\s+")) {
                        try {
                            uids.add(Long.parseLong(tok));
                        } catch (NumberFormatException ignored) {
                            // ignore malformed token safely
                        }
                    }
                }
            }
        }
        ensureOk(lines.get(lines.size() - 1).line, "UID SEARCH ALL");
        return uids;
    }

    /** Full fetch (never partial fetch per TS.46 v2.0 section 2.1.1.4). */
    public FetchedMessage fetchMessage(long uid) throws IOException, ImapException {
        String tag = nextTag();
        sendLine(tag + " UID FETCH " + uid + " (FLAGS INTERNALDATE BODY.PEEK[])", false);
        List<ImapLine> lines = readUntilTagged(tag);
        String last = lines.get(lines.size() - 1).line;
        ensureOk(last, "UID FETCH");

        Set<String> flags = new LinkedHashSet<>();
        String internalDate = "";
        byte[] bodyBytes = null;
        for (ImapLine l : lines) {
            if (l.line.startsWith("* ") && l.line.toUpperCase(Locale.ROOT).contains(" FETCH ")) {
                parseFlags(l.line, flags);
                internalDate = parseInternalDate(l.line);
                if (l.literal != null) {
                    bodyBytes = l.literal;
                }
            }
        }
        if (bodyBytes == null) {
            throw new ProtocolException("UID FETCH returned no message body literal for uid " + uid);
        }
        ParsedVoicemail vm = VvmMimeParser.parse(bodyBytes);
        return new FetchedMessage(uid, flags, internalDate, vm);
    }

    public void setFlag(long uid, String flag) throws IOException, ImapException {
        if (!OmtpConstants.ALLOWED_CLIENT_IMAP_FLAGS.contains(flag)) {
            throw new CommandNotAllowedException("flag not allowed by TS.46 section 2.1.1.12: " + flag);
        }
        String tag = nextTag();
        sendLine(tag + " UID STORE " + uid + " +FLAGS (" + flag + ")", false);
        List<ImapLine> lines = readUntilTagged(tag);
        ensureOk(lines.get(lines.size() - 1).line, "UID STORE");
    }

    public void markSeen(long uid) throws IOException, ImapException {
        setFlag(uid, OmtpConstants.FLAG_SEEN);
    }

    public void deleteAndExpunge(long uid) throws IOException, ImapException {
        setFlag(uid, OmtpConstants.FLAG_DELETED);
        String tag = nextTag();
        // RFC 4315 section 2.1: UID EXPUNGE removes only this message, not others that another
        // client has marked as deleted.
        sendLine(
                tag + (capabilities.contains("UIDPLUS") ? " UID EXPUNGE " + uid : " EXPUNGE"), false);
        List<ImapLine> lines = readUntilTagged(tag);
        ensureOk(lines.get(lines.size() - 1).line, "EXPUNGE");
    }

    /** Messages used and allowed in a mailbox. */
    public record Quota(long used, long limit) {}

    private static final Pattern MESSAGE_QUOTA =
            Pattern.compile("^\\* QUOTA .*\\bMESSAGE (\\d{1,9}) (\\d{1,9})", Pattern.CASE_INSENSITIVE);

    /** RFC 2087 section 4.3, {@code GETQUOTAROOT}; null when the server counts no messages. */
    public Quota messageQuota() throws IOException, ImapException {
        if (!capabilities.contains("QUOTA")) {
            return null;
        }
        String tag = nextTag();
        sendLine(tag + " GETQUOTAROOT INBOX", false);
        List<ImapLine> lines = readUntilTagged(tag);
        ensureOk(lines.get(lines.size() - 1).line, "GETQUOTAROOT");
        for (ImapLine l : lines) {
            Matcher m = MESSAGE_QUOTA.matcher(l.line);
            if (m.find()) {
                return new Quota(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)));
            }
        }
        return null;
    }

    public List<FetchedMessage> syncInbox() throws IOException, ImapException {
        selectInbox();
        List<Long> uids = listAllUids();
        List<FetchedMessage> results = new ArrayList<>();
        for (long uid : uids) {
            results.add(fetchMessage(uid));
        }
        return results;
    }

    @Override
    public void close() {
        if (socket != null && !socket.isClosed()) {
            try {
                // A server that stopped answering must not hold up the end as long as a read.
                socket.setSoTimeout(LOGOUT_TIMEOUT_MS);
                String tag = nextTag();
                sendLine(tag + " LOGOUT", false);
                readUntilTagged(tag);
            } catch (IOException ignored) {
                // best-effort logout on close
            }
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
        socket = null;
        in = null;
        out = null;
    }

    private String nextTag() {
        return "A" + tagCounter.incrementAndGet();
    }

    private void sendLine(String line, boolean sensitive) throws IOException {
        config.logger.accept(sensitive ? "C: [REDACTED]" : "C: " + line);
        out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private List<ImapLine> readUntilTagged(String tag) throws IOException {
        List<ImapLine> lines = new ArrayList<>();
        while (true) {
            ImapLine line = readImapLine();
            lines.add(line);
            if (line.line.startsWith(tag + " ")) {
                return lines;
            }
        }
    }

    /** Reads one response line; a literal (RFC 3501 section 4.3) is kept apart and its line continued. */
    private ImapLine readImapLine() throws IOException {
        StringBuilder text = new StringBuilder(readCrLfLine());
        byte[] literal = null;
        int size = parseTrailingLiteralSize(text.toString());
        while (size >= 0) {
            if (size > MAX_LITERAL_BYTES) {
                throw new IOException("IMAP literal too large: " + size);
            }
            byte[] data = readExactBytes(size);
            if (literal == null || data.length > literal.length) {
                literal = data;
            }
            // The rest of the response follows the literal and may hold more items, such as FLAGS.
            String rest = readCrLfLine();
            text.append(rest);
            size = parseTrailingLiteralSize(rest);
        }
        config.logger.accept("S: " + redactServerLine(text.toString()));
        return new ImapLine(text.toString(), literal);
    }

    private String redactServerLine(String line) {
        if (line.startsWith("+ ")) {
            return "+ [REDACTED]";
        }
        return line;
    }

    private String readCrLfLine() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                if (buf.size() == 0) {
                    throw new EOFException("IMAP server closed connection unexpectedly");
                }
                break;
            }
            if (b == '\n') {
                byte[] arr = buf.toByteArray();
                int end = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, end, StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
            prev = b;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private byte[] readExactBytes(int count) throws IOException {
        byte[] data = new byte[count];
        int offset = 0;
        while (offset < count) {
            int n = in.read(data, offset, count - offset);
            if (n < 0) {
                throw new EOFException("truncated IMAP literal (" + offset + "/" + count + ")");
            }
            offset += n;
        }
        return data;
    }

    private static int parseTrailingLiteralSize(String line) {
        if (!line.endsWith("}")) {
            return -1;
        }
        int open = line.lastIndexOf('{');
        if (open < 0 || open + 1 >= line.length() - 1) {
            return -1;
        }
        try {
            return Integer.parseInt(line.substring(open + 1, line.length() - 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void parseFlags(String line, Set<String> out) {
        int idx = line.toUpperCase(Locale.ROOT).indexOf("FLAGS (");
        if (idx < 0) {
            return;
        }
        int start = idx + "FLAGS (".length();
        int end = line.indexOf(')', start);
        if (end < 0) {
            return;
        }
        String inner = line.substring(start, end).trim();
        if (!inner.isEmpty()) {
            for (String f : inner.split("\\s+")) {
                out.add(f);
            }
        }
    }

    private static String parseInternalDate(String line) {
        int idx = line.toUpperCase(Locale.ROOT).indexOf("INTERNALDATE \"");
        if (idx < 0) {
            return "";
        }
        int start = idx + "INTERNALDATE \"".length();
        int end = line.indexOf('"', start);
        return end >= start ? line.substring(start, end) : "";
    }

    private static boolean isTaggedOk(String line) {
        int sp = line.indexOf(' ');
        if (sp < 0 || sp + 1 >= line.length()) {
            return false;
        }
        String rest = line.substring(sp + 1);
        return rest.equalsIgnoreCase("OK") || rest.toUpperCase(Locale.ROOT).startsWith("OK ");
    }

    private static String stripTagAndStatus(String line) {
        int sp1 = line.indexOf(' ');
        if (sp1 < 0) {
            return line;
        }
        int sp2 = line.indexOf(' ', sp1 + 1);
        return sp2 < 0 ? "" : line.substring(sp2 + 1).trim();
    }

    private static void ensureOk(String taggedLine, String commandName) throws ImapException {
        if (isTaggedOk(taggedLine)) {
            return;
        }
        String text = stripTagAndStatus(taggedLine);
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains(OmtpConstants.NO_RESERVATION_FAILED)) {
            throw new ReservationFailedException(commandName + ": " + text);
        }
        if (lower.contains(OmtpConstants.NO_COMMAND_NOT_ALLOWED)) {
            throw new CommandNotAllowedException(commandName + ": " + text);
        }
        throw new ImapException(commandName + " failed: " + taggedLine);
    }
}
