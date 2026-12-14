import java.io.OutputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

// Offline preflight only. Both fingerprints come from the independent release record.
public class VerifyPlayUpload {
    private static final Pattern SIGNATURE = Pattern.compile(
        "META-INF/(MANIFEST\\.MF|[A-Z0-9_-]{1,8}\\.(SF|RSA|DSA|EC))", Pattern.CASE_INSENSITIVE);

    private static String pin(String value) {
        String hex = value.replace(":", "");
        if (!hex.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("Expected SHA-256");
        return hex.toLowerCase(java.util.Locale.ROOT);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Expected AAB, upload SHA-256, app SHA-256");
        String upload = pin(args[1]);
        if (upload.equals(pin(args[2]))) throw new SecurityException("Use a separate upload key");
        var names = new HashSet<String>();
        var digest = MessageDigest.getInstance("SHA-256");
        var bundle = Path.of(args[0]);
        try (var jar = new JarFile(bundle.toFile(), true)) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (!names.add(entry.getName())) throw new SecurityException("Duplicate entry");
                if (entry.isDirectory() || SIGNATURE.matcher(entry.getName()).matches()) continue;
                // JarFile authenticates an entry only after its complete contents are read.
                try (var stream = jar.getInputStream(entry)) {
                    stream.transferTo(OutputStream.nullOutputStream());
                }
                var signers = entry.getCodeSigners();
                if (signers == null || signers.length != 1)
                    throw new SecurityException("Expected one verified signer per entry");
                var cert = (X509Certificate) signers[0].getSignerCertPath().getCertificates().get(0);
                cert.checkValidity();
                if (cert.getSubjectX500Principal().getName().contains("CN=Android Debug"))
                    throw new SecurityException("Debug signer");
                if (!upload.equals(HexFormat.of().formatHex(digest.digest(cert.getEncoded()))))
                    throw new SecurityException("Unexpected upload certificate");
            }
        }
        if (!names.contains("base/manifest/AndroidManifest.xml")) throw new SecurityException("Missing base manifest");
        System.out.println("Upload certificate verified. Check Play-delivered APKs separately.");
    }
}
