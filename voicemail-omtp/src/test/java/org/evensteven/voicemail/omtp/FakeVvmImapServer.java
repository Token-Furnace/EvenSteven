package org.evensteven.voicemail.omtp;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Small loopback GSMA TS.46 v2.0 fake IMAP4rev1 server for tests.
 *
 * <p>Supports STARTTLS (real TLS handshake upgrade), RFC 2831 DIGEST-MD5 with mutual rspauth,
 * SETMETADATA, SELECT INBOX, UID SEARCH ALL, UID FETCH (with MIME AMR/WAV/QCELP fixtures),
 * UID STORE (enforcing TS.46 flag allowlist), EXPUNGE, XCLOSE_NUT/CLOSE_NUT, LOGOUT, and
 * fault injection for negative tests.
 */
public final class FakeVvmImapServer implements Closeable {

    public static final class StoredMessage {
        public final long uid;
        public final Set<String> flags = Collections.synchronizedSet(new LinkedHashSet<>());
        public final String internalDate;
        public final byte[] rfc822;

        public StoredMessage(long uid, String internalDate, byte[] rfc822, String... initialFlags) {
            this.uid = uid;
            this.internalDate = internalDate;
            this.rfc822 = rfc822;
            Collections.addAll(this.flags, initialFlags);
        }
    }

    public enum FaultMode {
        NONE,
        NO_STARTTLS,
        NO_DIGEST_MD5_LOGIN_DISABLED,
        AUTH_ERROR_TABLE5,
        CORRUPT_RSPAUTH,
        SETMETADATA_UNRECOGNIZED,
        RESERVATION_FAILED_ON_FETCH,
        DROP_AFTER_CAPABILITY
    }

    private final ServerSocket serverSocket;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final SSLContext sslContext;
    private final String realm;
    private final String expectedUser;
    private final String expectedPassword;
    private final Map<Long, StoredMessage> inbox =
            Collections.synchronizedMap(new LinkedHashMap<>());
    private volatile boolean running = true;
    private volatile FaultMode faultMode = FaultMode.NONE;
    private volatile String table5ErrorText = OmtpConstants.NO_UNKNOWN_CLIENT;
    private final List<String> recordedCommands = new CopyOnWriteArrayList<>();
    private volatile String lastAcceptMetadata = null;
    private volatile boolean nutClosed = false;

    public FakeVvmImapServer(
            SSLContext sslContext, String realm, String expectedUser, String expectedPassword)
            throws IOException {
        this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        this.sslContext = sslContext;
        this.realm = realm;
        this.expectedUser = expectedUser;
        this.expectedPassword = expectedPassword;
        executor.submit(this::acceptLoop);
    }

    public int getPort() {
        return serverSocket.getLocalPort();
    }

    public String getHost() {
        return "127.0.0.1";
    }

    public void addMessage(StoredMessage msg) {
        inbox.put(msg.uid, msg);
    }

    public StoredMessage getMessage(long uid) {
        return inbox.get(uid);
    }

    public int getInboxSize() {
        return inbox.size();
    }

    public void setFaultMode(FaultMode mode) {
        this.faultMode = mode;
    }

    public void setTable5ErrorText(String text) {
        this.table5ErrorText = text;
    }

    public List<String> getRecordedCommands() {
        return recordedCommands;
    }

    public String getLastAcceptMetadata() {
        return lastAcceptMetadata;
    }

    public boolean isNutClosed() {
        return nutClosed;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                executor.submit(() -> handleClient(client));
            } catch (IOException e) {
                if (running) {
                    return;
                }
            }
        }
    }

    private void handleClient(Socket rawSocket) {
        Socket socket = rawSocket;
        boolean tls = false;
        boolean authed = false;
        boolean selected = false;
        try {
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            writeLine(out, "* OK Fake TS.46 VVM IMAP4rev1 Server Ready");

            while (running && !socket.isClosed()) {
                String line = readCrLfLine(in);
                if (line == null) {
                    break;
                }
                int sp = line.indexOf(' ');
                if (sp <= 0) {
                    writeLine(out, "* BAD Missing tag");
                    continue;
                }
                String tag = line.substring(0, sp);
                String rest = line.substring(sp + 1).trim();
                String upper = rest.toUpperCase(Locale.ROOT);
                recordedCommands.add(upper.startsWith("AUTHENTICATE") ? "AUTHENTICATE DIGEST-MD5" : rest);

                if (upper.equals("CAPABILITY")) {
                    StringBuilder caps = new StringBuilder("IMAP4rev1 QUOTA METADATA LOGINDISABLED");
                    if (!tls && faultMode != FaultMode.NO_STARTTLS && sslContext != null) {
                        caps.append(" STARTTLS");
                    }
                    if (faultMode != FaultMode.NO_DIGEST_MD5_LOGIN_DISABLED) {
                        caps.append(" AUTH=DIGEST-MD5");
                    }
                    writeLine(out, "* CAPABILITY " + caps);
                    writeLine(out, tag + " OK CAPABILITY completed");
                    if (faultMode == FaultMode.DROP_AFTER_CAPABILITY) {
                        break;
                    }
                } else if (upper.equals("STARTTLS")) {
                    if (tls || faultMode == FaultMode.NO_STARTTLS || sslContext == null) {
                        writeLine(out, tag + " NO STARTTLS not available");
                        continue;
                    }
                    writeLine(out, tag + " OK Begin TLS negotiation now");
                    SSLSocket ssl =
                            (SSLSocket)
                                    sslContext
                                            .getSocketFactory()
                                            .createSocket(
                                                    socket,
                                                    socket.getInetAddress().getHostAddress(),
                                                    socket.getPort(),
                                                    true);
                    ssl.setUseClientMode(false);
                    ssl.startHandshake();
                    socket = ssl;
                    in = new BufferedInputStream(socket.getInputStream());
                    out = socket.getOutputStream();
                    tls = true;
                } else if (upper.equals("AUTHENTICATE DIGEST-MD5")) {
                    if (faultMode == FaultMode.AUTH_ERROR_TABLE5) {
                        writeLine(out, tag + " NO " + table5ErrorText);
                        continue;
                    }
                    boolean ok = handleDigestMd5(tag, in, out);
                    if (ok) {
                        authed = true;
                    }
                } else if (upper.startsWith("LOGIN ")) {
                    writeLine(out, tag + " NO LOGIN is disabled");
                } else if (upper.startsWith("SETMETADATA ")) {
                    if (!authed) {
                        writeLine(out, tag + " NO Not authenticated");
                    } else if (faultMode == FaultMode.SETMETADATA_UNRECOGNIZED) {
                        writeLine(out, tag + " BAD SETMETADATA unrecognized IMAP4 command");
                    } else {
                        int firstQuote = rest.indexOf('"', rest.indexOf('('));
                        int lastQuote = rest.lastIndexOf('"');
                        if (firstQuote >= 0 && lastQuote > firstQuote) {
                            lastAcceptMetadata = rest.substring(firstQuote + 1, lastQuote);
                        }
                        writeLine(out, tag + " OK SETMETADATA complete");
                    }
                } else if (upper.equals("SELECT INBOX")) {
                    if (!authed) {
                        writeLine(out, tag + " NO Not authenticated");
                    } else {
                        selected = true;
                        writeLine(out, "* " + inbox.size() + " EXISTS");
                        writeLine(out, "* 0 RECENT");
                        writeLine(out, "* FLAGS (\\Seen \\Deleted \\Recent)");
                        writeLine(out, tag + " OK [READ-WRITE] SELECT completed");
                    }
                } else if (upper.equals("EXAMINE INBOX")) {
                    if (!authed) {
                        writeLine(out, tag + " NO Not authenticated");
                    } else {
                        selected = true;
                        writeLine(out, "* " + inbox.size() + " EXISTS");
                        writeLine(out, "* 0 RECENT");
                        writeLine(out, "* FLAGS (\\Seen \\Deleted \\Recent)");
                        writeLine(out, tag + " OK [UIDVALIDITY 4242] [READ-ONLY] EXAMINE completed");
                    }
                } else if (upper.equals("UID SEARCH ALL")) {
                    if (!selected) {
                        writeLine(out, tag + " NO Select mailbox first");
                    } else {
                        StringBuilder ids = new StringBuilder();
                        synchronized (inbox) {
                            for (Long uid : inbox.keySet()) {
                                if (ids.length() > 0) ids.append(' ');
                                ids.append(uid);
                            }
                        }
                        writeLine(out, "* SEARCH" + (ids.length() > 0 ? " " + ids : ""));
                        writeLine(out, tag + " OK UID SEARCH completed");
                    }
                } else if (upper.equals("UID FETCH 1:* (UID INTERNALDATE BODY.PEEK[HEADER.FIELDS (MESSAGE-ID)])")) {
                    if (!selected) {
                        writeLine(out, tag + " NO Select mailbox first");
                    } else {
                        synchronized (inbox) {
                            for (StoredMessage msg : inbox.values()) {
                                writeLine(
                                        out,
                                        "* 1 FETCH (UID "
                                                + msg.uid
                                                + " INTERNALDATE \""
                                                + msg.internalDate
                                                + "\" BODY[HEADER.FIELDS (\"MESSAGE-ID\")] {"
                                                + (headerOf(msg).length() + "}"));
                                out.write(headerOf(msg).getBytes(StandardCharsets.US_ASCII));
                                writeLine(out, ")");
                            }
                        }
                        writeLine(out, tag + " OK UID FETCH completed");
                    }
                } else if (upper.startsWith("UID FETCH ")) {
                    if (!selected) {
                        writeLine(out, tag + " NO Select mailbox first");
                    } else if (upper.contains("<") && upper.contains(">")) {
                        // TS.46 v2.0 section 2.1.1.4: partial body fetch forbidden.
                        writeLine(out, tag + " NO command not allowed");
                    } else if (faultMode == FaultMode.RESERVATION_FAILED_ON_FETCH) {
                        writeLine(out, tag + " NO reservation failed");
                    } else {
                        String[] toks = rest.split("\\s+");
                        long uid;
                        try {
                            uid = Long.parseLong(toks[2]);
                        } catch (NumberFormatException e) {
                            writeLine(out, tag + " NO bad uid");
                            continue;
                        }
                        StoredMessage msg = inbox.get(uid);
                        if (msg == null) {
                            writeLine(out, tag + " NO message not found");
                        } else {
                            String flagsStr = String.join(" ", msg.flags);
                            String header =
                                    "* 1 FETCH (UID "
                                            + msg.uid
                                            + " FLAGS ("
                                            + flagsStr
                                            + ") INTERNALDATE \""
                                            + msg.internalDate
                                            + "\" BODY[] {"
                                            + msg.rfc822.length
                                            + "}";
                            writeLine(out, header);
                            out.write(msg.rfc822);
                            writeLine(out, ")");
                            out.flush();
                            writeLine(out, tag + " OK UID FETCH completed");
                        }
                    }
                } else if (upper.startsWith("UID STORE ")) {
                    if (!selected) {
                        writeLine(out, tag + " NO Select mailbox first");
                    } else {
                        handleUidStore(tag, rest, out);
                    }
                } else if (upper.equals("EXPUNGE")) {
                    if (!selected) {
                        writeLine(out, tag + " NO Select mailbox first");
                    } else {
                        List<Long> toRemove = new ArrayList<>();
                        synchronized (inbox) {
                            for (StoredMessage msg : inbox.values()) {
                                if (msg.flags.contains(OmtpConstants.FLAG_DELETED)) {
                                    toRemove.add(msg.uid);
                                }
                            }
                            for (Long uid : toRemove) {
                                inbox.remove(uid);
                                writeLine(out, "* 1 EXPUNGE");
                            }
                        }
                        writeLine(out, tag + " OK EXPUNGE completed");
                    }
                } else if (upper.equals("XCLOSE_NUT") || upper.equals("CLOSE_NUT")) {
                    if (!authed) {
                        writeLine(out, tag + " NO Not authenticated");
                    } else {
                        nutClosed = true;
                        writeLine(out, tag + " OK NUT closed");
                    }
                } else if (upper.equals("LOGOUT")) {
                    writeLine(out, "* BYE Fake server logging out");
                    writeLine(out, tag + " OK LOGOUT completed");
                    break;
                } else {
                    writeLine(out, tag + " NO command not allowed");
                }
            }
        } catch (IOException ignored) {
            // client closed or dropped
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private boolean handleDigestMd5(String tag, BufferedInputStream in, OutputStream out)
            throws IOException {
        byte[] nonceBytes = new byte[12];
        new SecureRandom().nextBytes(nonceBytes);
        String nonce = Base64.getEncoder().encodeToString(nonceBytes);
        String challenge =
                "realm=\""
                        + realm
                        + "\",nonce=\""
                        + nonce
                        + "\",qop=\"auth\",algorithm=md5-sess,charset=utf-8";
        writeLine(
                out,
                "+ " + Base64.getEncoder().encodeToString(challenge.getBytes(StandardCharsets.UTF_8)));

        String respLine = readCrLfLine(in);
        if (respLine == null || respLine.isEmpty()) {
            writeLine(out, tag + " NO invalid password");
            return false;
        }
        String decoded =
                new String(Base64.getDecoder().decode(respLine.trim()), StandardCharsets.UTF_8);
        Map<String, String> params;
        try {
            params = DigestMd5Utils.parseDigestMessage(decoded);
        } catch (IllegalArgumentException e) {
            writeLine(out, tag + " NO application error");
            return false;
        }

        String user = params.getOrDefault("username", "");
        if (!expectedUser.equals(user)) {
            writeLine(out, tag + " NO " + OmtpConstants.NO_UNKNOWN_USER);
            return false;
        }
        boolean utf8 = "utf-8".equalsIgnoreCase(params.getOrDefault("charset", ""));
        DigestMd5Utils.Data verify =
                new DigestMd5Utils.Data(
                        expectedUser,
                        expectedPassword,
                        params.getOrDefault("realm", realm),
                        nonce,
                        params.getOrDefault("nc", "00000001"),
                        params.getOrDefault("cnonce", ""),
                        params.getOrDefault("digest-uri", ""),
                        params.getOrDefault("qop", "auth"),
                        utf8);
        String expectedResp = DigestMd5Utils.computeResponse(verify, false);
        String actualResp = params.getOrDefault("response", "");
        if (!expectedResp.equals(actualResp)) {
            writeLine(out, tag + " NO " + OmtpConstants.NO_INVALID_PASSWORD);
            return false;
        }

        String rspAuth = DigestMd5Utils.computeResponse(verify, true);
        if (faultMode == FaultMode.CORRUPT_RSPAUTH) {
            rspAuth = "00000000000000000000000000000000";
        }
        String rspLine = "rspauth=" + rspAuth;
        writeLine(
                out,
                "+ " + Base64.getEncoder().encodeToString(rspLine.getBytes(StandardCharsets.US_ASCII)));

        // Wait for empty acknowledgment (or client aborting with '*')
        String ack = readCrLfLine(in);
        if (ack == null || ack.equals("*")) {
            writeLine(out, tag + " NO authentication aborted");
            return false;
        }
        writeLine(out, tag + " OK User logged in");
        return true;
    }

    private void handleUidStore(String tag, String rest, OutputStream out) throws IOException {
        String[] toks = rest.split("\\s+");
        if (toks.length < 5) {
            writeLine(out, tag + " BAD syntax");
            return;
        }
        long uid = Long.parseLong(toks[2]);
        StoredMessage msg = inbox.get(uid);
        if (msg == null) {
            writeLine(out, tag + " NO message not found");
            return;
        }
        int lp = rest.indexOf('(');
        int rp = rest.indexOf(')', lp + 1);
        if (lp < 0 || rp < 0) {
            writeLine(out, tag + " BAD missing flags");
            return;
        }
        String[] flags = rest.substring(lp + 1, rp).trim().split("\\s+");
        for (String f : flags) {
            if (!OmtpConstants.ALLOWED_CLIENT_IMAP_FLAGS.contains(f)) {
                writeLine(out, tag + " NO " + OmtpConstants.NO_COMMAND_NOT_ALLOWED);
                return;
            }
            msg.flags.add(f);
        }
        writeLine(out, tag + " OK UID STORE completed");
    }

    /** The Message-ID header of a message and the empty line after it, as BODY[HEADER.FIELDS] returns them. */
    private static String headerOf(StoredMessage msg) {
        for (String line : new String(msg.rfc822, StandardCharsets.ISO_8859_1).split("\r\n\r\n")[0].split("\r\n(?![ \t])")) {
            if (line.toLowerCase(java.util.Locale.ROOT).startsWith("message-id:")) return line + "\r\n\r\n";
        }
        return "\r\n";
    }

    private static void writeLine(OutputStream out, String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static String readCrLfLine(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                if (buf.size() == 0) {
                    return null;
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
        return buf.toString(StandardCharsets.ISO_8859_1);
    }

    public static byte[] buildMultipartVoiceMessage(
            String from,
            String to,
            String date,
            String messageId,
            int durationSec,
            String mimeType,
            String filename,
            byte[] audioBytes) {
        String boundary = "VVM-BOUNDARY-12345";
        String b64 = Base64.getMimeEncoder(76, new byte[] {'\r', '\n'}).encodeToString(audioBytes);
        String msg =
                "From: "
                        + from
                        + "\r\n"
                        + "To: "
                        + to
                        + "\r\n"
                        + "Date: "
                        + date
                        + "\r\n"
                        + "Message-Id: "
                        + messageId
                        + "\r\n"
                        + "Message-Context: voice-message\r\n"
                        + "Content-Duration: "
                        + durationSec
                        + "\r\n"
                        + "MIME-Version: 1.0 (Voice Version 2.0)\r\n"
                        + "Content-Type: Multipart/voice-message; boundary=\""
                        + boundary
                        + "\"\r\n"
                        + "\r\n"
                        + "--"
                        + boundary
                        + "\r\n"
                        + "Content-Type: text/plain; charset=utf-8\r\n"
                        + "Content-Transfer-Encoding: 7bit\r\n"
                        + "\r\n"
                        + "Voice message attached.\r\n"
                        + "--"
                        + boundary
                        + "\r\n"
                        + "Content-Type: "
                        + mimeType
                        + "\r\n"
                        + "Content-Transfer-Encoding: base64\r\n"
                        + "Content-Disposition: attachment; filename=\""
                        + filename
                        + "\"\r\n"
                        + "Content-Duration: "
                        + durationSec
                        + "\r\n"
                        + "\r\n"
                        + b64
                        + "\r\n"
                        + "--"
                        + boundary
                        + "--\r\n";
        return msg.getBytes(StandardCharsets.ISO_8859_1);
    }

    @Override
    public void close() {
        running = false;
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // ignore
        }
        executor.shutdownNow();
    }
}
