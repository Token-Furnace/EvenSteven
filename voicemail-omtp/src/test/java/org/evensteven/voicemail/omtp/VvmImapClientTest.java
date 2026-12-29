package org.evensteven.voicemail.omtp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.TrustManagerFactory;
import org.evensteven.voicemail.omtp.FakeVvmImapServer.FaultMode;
import org.evensteven.voicemail.omtp.FakeVvmImapServer.StoredMessage;
import org.evensteven.voicemail.omtp.VvmImapClient.Config;
import org.evensteven.voicemail.omtp.VvmImapClient.FetchedMessage;
import org.evensteven.voicemail.omtp.VvmImapClient.TlsPolicy;
import org.evensteven.voicemail.omtp.VvmImapExceptions.AuthErrorCode;
import org.evensteven.voicemail.omtp.VvmImapExceptions.AuthenticationException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.CommandNotAllowedException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.InvalidResponseAuthException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.ReservationFailedException;
import org.evensteven.voicemail.omtp.VvmImapExceptions.TlsRequiredException;
import org.junit.BeforeClass;
import org.junit.Test;

public class VvmImapClientTest {

    private static SSLContext testSslContext;
    private static final String USER = "15550100123@example.test";
    private static final String PASS = "SuperSecretVvmPass!9";

    // Minimal valid synthetic AMR-NB header + frame bytes (not real audio)
    private static final byte[] FAKE_AMR =
            "#!AMR\n\u0001\u0002\u0003\u0004\u0005".getBytes(StandardCharsets.ISO_8859_1);
    // Minimal synthetic RIFF/WAVE header bytes
    private static final byte[] FAKE_WAV =
            "RIFF\u0010\u0000\u0000\u0000WAVEfmt ".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] FAKE_QCELP = new byte[] {0x01, 0x02, 0x03};

    @BeforeClass
    public static void createEphemeralTestTlsContext() throws Exception {
        // Generate an ephemeral self-signed PKCS12 keystore in temp dir using JDK keytool.
        // No private keys are checked into source control.
        File ksFile = Files.createTempFile("vvm-test-ks", ".p12").toFile();
        ksFile.deleteOnExit();
        ksFile.delete(); // keytool refuses to overwrite an empty file

        String ksPass = "testpass123";
        Process p =
                new ProcessBuilder(
                                "keytool",
                                "-genkeypair",
                                "-alias",
                                "vvmtest",
                                "-keyalg",
                                "RSA",
                                "-keysize",
                                "2048",
                                "-validity",
                                "1",
                                "-storetype",
                                "PKCS12",
                                "-keystore",
                                ksFile.getAbsolutePath(),
                                "-storepass",
                                ksPass,
                                "-keypass",
                                ksPass,
                                "-dname",
                                "CN=127.0.0.1",
                                "-ext",
                                "SAN=IP:127.0.0.1")
                        .redirectErrorStream(true)
                        .start();
        int exit = p.waitFor();
        assertEquals("keytool failed to generate ephemeral test cert", 0, exit);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(ksFile)) {
            ks.load(fis, ksPass.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, ksPass.toCharArray());
        TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);

        testSslContext = SSLContext.getInstance("TLS");
        testSslContext.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
    }

    private Config makeConfig(FakeVvmImapServer server, String pass, TlsPolicy policy, List<String> logs) {
        return new Config(
                server.getHost(),
                server.getPort(),
                USER,
                pass,
                policy,
                testSslContext.getSocketFactory(),
                5000,
                5000,
                "audio/amr,audio/wav;codec=g711a",
                logs::add);
    }

    @Test
    public void fullSyncWithStartTlsDigestMd5SetMetadataAmrWavSeenAndDeleted() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            server.addMessage(
                    new StoredMessage(
                            101L,
                            "27-Dec-2026 16:33:30 +0000",
                            FakeVvmImapServer.buildMultipartVoiceMessage(
                                    "15550105555@example.test",
                                    USER,
                                    "Sun, 27 Dec 2026 16:33:30 +0000",
                                    "<101@vvm.test>",
                                    17,
                                    "audio/amr",
                                    "vm101.amr",
                                    FAKE_AMR)));
            server.addMessage(
                    new StoredMessage(
                            102L,
                            "27-Dec-2026 16:35:00 +0000",
                            FakeVvmImapServer.buildMultipartVoiceMessage(
                                    "Unknown@example.test",
                                    USER,
                                    "Sun, 27 Dec 2026 16:35:00 +0000",
                                    "<102@vvm.test>",
                                    9,
                                    "audio/wav; codec=\"g711a\"",
                                    "vm102.wav",
                                    FAKE_WAV)));
            server.addMessage(
                    new StoredMessage(
                            103L,
                            "27-Dec-2026 16:36:00 +0000",
                            FakeVvmImapServer.buildMultipartVoiceMessage(
                                    "15550106666@example.test",
                                    USER,
                                    "Sun, 27 Dec 2026 16:36:00 +0000",
                                    "<103@vvm.test>",
                                    5,
                                    "audio/qcelp",
                                    "vm103.qcp",
                                    FAKE_QCELP)));

            List<String> logs = new ArrayList<>();
            try (VvmImapClient client = new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, logs))) {
                client.connectAndAuthenticate();
                assertTrue("STARTTLS must be active", client.isTlsActive());
                assertTrue(client.isAuthenticated());
                assertTrue(client.wasMetadataAccepted());
                assertEquals("audio/amr,audio/wav;codec=g711a", server.getLastAcceptMetadata());

                List<FetchedMessage> msgs = client.syncInbox();
                assertEquals(3, msgs.size());

                // UID 101: AMR supported
                FetchedMessage m1 = msgs.get(0);
                assertEquals(101L, m1.uid());
                assertEquals("audio/amr", m1.voicemail().audioMimeType());
                assertTrue(m1.voicemail().codecSupported());
                assertFalse(m1.voicemail().isRestrictedCli());
                assertEquals(17, m1.voicemail().durationSeconds());
                assertArrayEquals(FAKE_AMR, m1.voicemail().audioBytes());

                // UID 102: WAV supported, restricted CLI detected
                FetchedMessage m2 = msgs.get(1);
                assertEquals(102L, m2.uid());
                assertEquals("audio/wav", m2.voicemail().audioMimeType());
                assertEquals("g711a", m2.voicemail().audioCodecParam());
                assertTrue(m2.voicemail().codecSupported());
                assertTrue(m2.voicemail().isRestrictedCli());
                assertArrayEquals(FAKE_WAV, m2.voicemail().audioBytes());

                // UID 103: QCELP cleanly marked unsupported
                FetchedMessage m3 = msgs.get(2);
                assertEquals(103L, m3.uid());
                assertEquals("audio/qcelp", m3.voicemail().audioMimeType());
                assertFalse(m3.voicemail().codecSupported());

                // Mark 101 as \Seen
                client.markSeen(101L);
                assertTrue(server.getMessage(101L).flags.contains(OmtpConstants.FLAG_SEEN));

                // Delete 102 (\Deleted + EXPUNGE)
                client.deleteAndExpunge(102L);
                assertEquals(2, server.getInboxSize());

                // Unsupported IMAP flag rejected before hitting server
                try {
                    client.setFlag(101L, "\\Flagged");
                    fail("expected CommandNotAllowedException for \\Flagged");
                } catch (CommandNotAllowedException expected) {
                    // ok
                }
            }

            // Ensure logs NEVER leaked the password
            String joinedLogs = String.join("\n", logs);
            assertFalse("password leaked into logs!", joinedLogs.contains(PASS));
        }
    }

    @Test
    public void requireTlsFailsClosedWhenServerLacksStartTls() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            server.setFaultMode(FaultMode.NO_STARTTLS);
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                fail("expected TlsRequiredException");
            } catch (TlsRequiredException expected) {
                // ok
            }
        }
    }

    @Test
    public void startTlsRejectsCertificateForAnotherEndpointName() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            Config wrongName = new Config(
                    "not-the-certificate-name.invalid", server.getPort(), USER, PASS,
                    TlsPolicy.REQUIRE_TLS, testSslContext.getSocketFactory(), 5000, 5000,
                    "audio/amr", null);
            try (VvmImapClient client = new VvmImapClient(wrongName, (host, port, timeout) -> {
                Socket socket = new Socket(server.getHost(), port);
                socket.setSoTimeout(timeout);
                return socket;
            })) {
                client.connectAndAuthenticate();
                fail("STARTTLS must reject a certificate for another host");
            } catch (SSLHandshakeException expected) {
                // Endpoint identification rejected the trusted test certificate's wrong name.
            }
        }
    }

    @Test
    public void implicitTlsRejectsCertificateForAnotherEndpointName() throws Exception {
        try (SSLServerSocket server = (SSLServerSocket) testSslContext.getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread peer = new Thread(() -> {
                try (Socket accepted = server.accept()) {
                    accepted.getInputStream().read();
                } catch (Exception ignored) {
                    // A rejected TLS handshake is the expected negative control.
                }
            });
            peer.start();
            Config wrongName = new Config(
                    "not-the-certificate-name.invalid", server.getLocalPort(), USER, PASS,
                    TlsPolicy.IMPLICIT_TLS, testSslContext.getSocketFactory(), 5000, 5000,
                    "audio/amr", null);
            try (VvmImapClient client = new VvmImapClient(wrongName, (host, port, timeout) -> {
                Socket socket = new Socket("127.0.0.1", port);
                socket.setSoTimeout(timeout);
                return socket;
            })) {
                client.connectAndAuthenticate();
                fail("implicit TLS must reject a certificate for another host");
            } catch (SSLHandshakeException expected) {
                // Endpoint identification runs during the implicit TLS handshake too.
            } finally {
                peer.join(5000);
            }
        }
    }

    @Test
    public void wrongPasswordAndAllTable5AuthErrorsAreMapped() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            // Wrong password
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, "WrongPass!", TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                fail("expected AuthenticationException for wrong password");
            } catch (AuthenticationException expected) {
                assertEquals(AuthErrorCode.INVALID_PASSWORD, expected.code);
            }

            // All Table 5 error strings from TS.46 v2.0 section 2.1.1.2
            String[][] cases = {
                {OmtpConstants.NO_UNKNOWN_USER, AuthErrorCode.UNKNOWN_USER.name()},
                {OmtpConstants.NO_UNKNOWN_CLIENT, AuthErrorCode.UNKNOWN_CLIENT.name()},
                {OmtpConstants.NO_INVALID_PASSWORD, AuthErrorCode.INVALID_PASSWORD.name()},
                {OmtpConstants.NO_MAILBOX_NOT_INITIALIZED, AuthErrorCode.MAILBOX_NOT_INITIALIZED.name()},
                {OmtpConstants.NO_SERVICE_IS_NOT_PROVISIONED, AuthErrorCode.SERVICE_NOT_PROVISIONED.name()},
                {OmtpConstants.NO_SERVICE_IS_NOT_ACTIVATED, AuthErrorCode.SERVICE_NOT_ACTIVATED.name()},
                {OmtpConstants.NO_USER_IS_BLOCKED, AuthErrorCode.USER_IS_BLOCKED.name()},
                {OmtpConstants.NO_APPLICATION_ERROR, AuthErrorCode.APPLICATION_ERROR.name()}
            };
            server.setFaultMode(FaultMode.AUTH_ERROR_TABLE5);
            for (String[] c : cases) {
                server.setTable5ErrorText(c[0]);
                try (VvmImapClient client =
                        new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                    client.connectAndAuthenticate();
                    fail("expected AuthenticationException for " + c[0]);
                } catch (AuthenticationException expected) {
                    assertEquals(c[1], expected.code.name());
                }
            }
        }
    }

    @Test
    public void corruptRspAuthAndLoginDisabledRejected() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            server.setFaultMode(FaultMode.CORRUPT_RSPAUTH);
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                fail("expected InvalidResponseAuthException");
            } catch (InvalidResponseAuthException expected) {
                // ok
            }

            server.setFaultMode(FaultMode.NO_DIGEST_MD5_LOGIN_DISABLED);
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                fail("expected AuthenticationException when DIGEST-MD5 absent");
            } catch (AuthenticationException expected) {
                assertTrue(expected.getMessage().contains("LOGIN disabled"));
            }
        }
    }

    @Test
    public void arrivalsCarryDateAndMessageIdEvenFoldedOrMissing() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            String date = "27-Dec-2026 16:33:30 +0000";
            server.addMessage(new StoredMessage(7L, date, "From: a@b\r\nMessage-ID: <7@vvm.test>\r\n\r\nx".getBytes()));
            server.addMessage(new StoredMessage(8L, date, "Message-Id:\r\n <8@vvm.test>\r\nFrom: a@b\r\n\r\nx".getBytes()));
            server.addMessage(new StoredMessage(9L, date, "From: a@b\r\n\r\nMessage-ID: <body@x>".getBytes()));
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                client.selectInbox();
                assertEquals(
                        Map.of(
                                7L, new VvmImapClient.Arrival(date, "<7@vvm.test>"),
                                8L, new VvmImapClient.Arrival(date, "<8@vvm.test>"),
                                9L, new VvmImapClient.Arrival(date, "")),
                        client.listArrivals());
            }
        }
    }

    @Test
    public void legacySetMetadataBadToleratedAndReservationFailedMapped() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            server.addMessage(
                    new StoredMessage(
                            201L,
                            "27-Dec-2026 16:33:30 +0000",
                            FakeVvmImapServer.buildMultipartVoiceMessage(
                                    "15550107777@example.test",
                                    USER,
                                    "Sun, 27 Dec 2026 16:33:30 +0000",
                                    "<201@vvm.test>",
                                    8,
                                    "audio/amr",
                                    "vm201.amr",
                                    FAKE_AMR)));
            server.setFaultMode(FaultMode.SETMETADATA_UNRECOGNIZED);
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                assertFalse(client.wasMetadataAccepted());
                assertEquals(1, client.syncInbox().size());
            }

            server.setFaultMode(FaultMode.RESERVATION_FAILED_ON_FETCH);
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                client.syncInbox();
                fail("expected ReservationFailedException");
            } catch (ReservationFailedException expected) {
                // ok
            }
        }
    }

    @Test
    public void midSessionDisconnectThrowsEofException() throws Exception {
        try (FakeVvmImapServer server = new FakeVvmImapServer(testSslContext, "vvm.test", USER, PASS)) {
            server.setFaultMode(FaultMode.DROP_AFTER_CAPABILITY);
            try (VvmImapClient client =
                    new VvmImapClient(makeConfig(server, PASS, TlsPolicy.REQUIRE_TLS, new ArrayList<>()))) {
                client.connectAndAuthenticate();
                fail("expected EOFException on server drop");
            } catch (EOFException expected) {
                // ok
            }
        }
    }
}
