package pl.aiwcorpo.mcp.connector.tls;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * Certificates for the stub of a foreign server, made with the keytool of the running JDK: a self-signed one, and ones signed by a test
 * authority (the second names another address, for the hostname check). Generated at test time, never committed.
 */
public final class TestCertificates {

    private static final String PASSWORD = "changeit";

    public final Path authorityPem;
    public final Path selfSigned;
    public final Path signed;
    public final Path signedForAnotherName;

    private TestCertificates(Path authorityPem, Path selfSigned, Path signed, Path signedForAnotherName) {
        this.authorityPem = authorityPem;
        this.selfSigned = selfSigned;
        this.signed = signed;
        this.signedForAnotherName = signedForAnotherName;
    }

    public static TestCertificates generate(Path directory, String address) {
        try {
            Path ca = directory.resolve("ca.p12");
            Path authorityPem = directory.resolve("ca.pem");
            keytool("-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=Connector Test CA", "-ext", "bc:c",
                    "-validity", "30", "-storetype", "PKCS12", "-keystore", ca.toString(), "-storepass", PASSWORD);
            keytool("-exportcert", "-rfc", "-alias", "ca", "-keystore", ca.toString(), "-storepass", PASSWORD, "-file", authorityPem.toString());
            Path selfSigned = directory.resolve("self.p12");
            keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=stub self-signed",
                    "-ext", "san=ip:" + address + ",dns:foreign.test", "-validity", "30", "-storetype", "PKCS12", "-keystore",
                    selfSigned.toString(), "-storepass", PASSWORD);
            Path signed = signedBy(directory, ca, authorityPem, "signed", "ip:" + address + ",dns:foreign.test");
            Path other = signedBy(directory, ca, authorityPem, "other", "ip:10.254.254.254,dns:other.test");
            return new TestCertificates(authorityPem, selfSigned, signed, other);
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("cannot generate the test certificates", e);
        }
    }

    private static Path signedBy(Path directory, Path ca, Path authorityPem, String name, String san) throws IOException, InterruptedException {
        Path store = directory.resolve(name + ".p12");
        Path request = directory.resolve(name + ".csr");
        Path certificate = directory.resolve(name + ".pem");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=stub " + name, "-validity", "30",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", PASSWORD);
        keytool("-certreq", "-alias", "server", "-keystore", store.toString(), "-storepass", PASSWORD, "-file", request.toString());
        keytool("-gencert", "-alias", "ca", "-keystore", ca.toString(), "-storepass", PASSWORD, "-infile", request.toString(),
                "-outfile", certificate.toString(), "-rfc", "-ext", "san=" + san, "-ext", "eku=serverAuth", "-validity", "30");
        keytool("-importcert", "-alias", "ca", "-file", authorityPem.toString(), "-keystore", store.toString(), "-storepass", PASSWORD, "-noprompt");
        keytool("-importcert", "-alias", "server", "-file", certificate.toString(), "-keystore", store.toString(), "-storepass", PASSWORD);
        return store;
    }

    private static void keytool(String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (process.waitFor() != 0) {
            throw new IllegalStateException("keytool " + arguments[0] + " failed: " + output);
        }
    }

    public static SSLContext serverContext(Path store) {
        try {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(store)) {
                keys.load(in, PASSWORD.toCharArray());
            }
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(keys, PASSWORD.toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(factory.getKeyManagers(), null, null);
            return context;
        } catch (Exception e) {
            throw new IllegalStateException("cannot open " + store.getFileName(), e);
        }
    }

    /** Fingerprint of the leaf certificate in a store, as the connector reports it. */
    public static String fingerprintOf(Path store) {
        try {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(store)) {
                keys.load(in, PASSWORD.toCharArray());
            }
            return CertificateView.fingerprint((X509Certificate) keys.getCertificate("server"));
        } catch (Exception e) {
            throw new IllegalStateException("cannot read " + store.getFileName(), e);
        }
    }
}
