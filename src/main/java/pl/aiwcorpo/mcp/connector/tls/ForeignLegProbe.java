package pl.aiwcorpo.mcp.connector.tls;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pl.aiwcorpo.mcp.connector.address.AddressRule;
import pl.aiwcorpo.mcp.connector.address.ForeignUrl;
import pl.aiwcorpo.mcp.connector.foreign.ForeignCallException;
import pl.aiwcorpo.mcp.connector.tls.LegObservation.Approved;

/**
 * Looks at the leg from the connector to a foreign server: the address rule first, then a connection to an address the rule allowed (never
 * a second lookup of the name, so the address checked is the address used), then the TLS handshake. The handshake accepts any certificate
 * on purpose: its job is to read the certificate and report whether it would pass, not to decide whether to talk to the server.
 */
public final class ForeignLegProbe implements LegProbe {

    private static final Logger LOG = LoggerFactory.getLogger(ForeignLegProbe.class);

    private final TrustedAuthorities authorities;

    public ForeignLegProbe(TrustedAuthorities authorities) {
        this.authorities = authorities;
    }

    /** @param timeout bound for the whole check: name resolution, connect and handshake each get at most this */
    @Override
    public LegObservation.Result probe(ForeignUrl url, AddressRule rule, Approved approved, Duration timeout) {
        List<InetAddress> addresses;
        switch (rule.classifyHost(url.host())) {
            case AddressRule.Malformed malformed -> {
                return new LegObservation.Result(LegObservation.ADDRESS_REFUSED, null);
            }
            case AddressRule.Literal literal -> {
                if (!literal.decision().allowed()) {
                    return new LegObservation.Result(LegObservation.ADDRESS_REFUSED, null);
                }
                addresses = List.of(literal(literal.address()));
            }
            case AddressRule.Name name -> {
                List<InetAddress> resolved = resolve(name.host(), timeout);
                if (resolved == null || resolved.isEmpty()) {
                    return new LegObservation.Result(LegObservation.UNREACHABLE, null);
                }
                if (!rule.hostDecision(resolved.stream().map(InetAddress::getHostAddress).toList()).allowed()) {
                    return new LegObservation.Result(LegObservation.ADDRESS_REFUSED, null);
                }
                addresses = resolved;
            }
        }
        for (InetAddress address : addresses) {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(address, url.port()), (int) timeout.toMillis());
                return url.https() ? handshake(socket, url, approved, timeout) : plain(approved);
            } catch (IOException e) {
                closeQuietly(socket);
            }
        }
        return new LegObservation.Result(LegObservation.UNREACHABLE, null);
    }

    /**
     * Whether the address rule allows every address the host of the URL stands for now. Asked before each operation on a foreign server, so a name
     * that began to point at an address the rule refuses stops being used. A client built with an address pin does not resolve the name again;
     * this is the check for the literal and the early refusal before a permit is spent.
     */
    public static boolean allows(ForeignUrl url, AddressRule rule, Duration timeout) {
        return switch (rule.classifyHost(url.host())) {
            case AddressRule.Malformed malformed -> false;
            case AddressRule.Literal literal -> literal.decision().allowed();
            case AddressRule.Name name -> {
                List<InetAddress> resolved = resolve(name.host(), timeout);
                yield resolved != null && !resolved.isEmpty()
                        && rule.hostDecision(resolved.stream().map(InetAddress::getHostAddress).toList()).allowed();
            }
        };
    }

    /**
     * The address one operation on a foreign server connects to: the host is resolved here, every address is checked, and the first one is
     * returned for the caller to connect to, so the name is not resolved again between the check and the connection.
     *
     * @throws ForeignCallException {@code ADDRESS_REFUSED} when the rule refuses an address of the host, {@code UNREACHABLE} when it does not resolve
     */
    public static InetAddress vetted(String host, AddressRule rule, Duration timeout) {
        List<InetAddress> resolved = resolve(host, timeout);
        if (resolved == null || resolved.isEmpty()) {
            throw new ForeignCallException(ForeignCallException.Kind.UNAVAILABLE, ForeignCallException.Reason.UNREACHABLE);
        }
        if (!rule.hostDecision(resolved.stream().map(InetAddress::getHostAddress).toList()).allowed()) {
            throw new ForeignCallException(ForeignCallException.Kind.UNAVAILABLE, ForeignCallException.Reason.ADDRESS_REFUSED);
        }
        return resolved.getFirst();
    }

    private static LegObservation.Result plain(Approved approved) {
        if (approved != null && !approved.mode().equals("plain")) {
            return new LegObservation.Result(LegObservation.TLS_HANDSHAKE_FAILED, null);
        }
        return new LegObservation.Result(LegObservation.OK, null);
    }

    private LegObservation.Result handshake(Socket tcp, ForeignUrl url, Approved approved, Duration timeout) {
        try (SSLSocket tls = (SSLSocket) readingContext().getSocketFactory().createSocket(tcp, bare(url.host()), url.port(), true)) {
            tls.setSoTimeout((int) timeout.toMillis());
            tls.startHandshake();
            Certificate[] peer = tls.getSession().getPeerCertificates();
            X509Certificate[] chain = new X509Certificate[peer.length];
            for (int i = 0; i < peer.length; i++) {
                chain[i] = (X509Certificate) peer[i];
            }
            boolean validates = authorities.validates(chain, url.host());
            return LegObservation.decide(approved, CertificateView.of(chain[0], validates));
        } catch (SSLPeerUnverifiedException e) {
            return LegObservation.decide(approved, null);
        } catch (IOException e) {
            LOG.debug("event=foreign_handshake_failed reason={}", e.getClass().getSimpleName());
            return LegObservation.decide(approved, null);
        }
    }

    private static SSLContext readingContext() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{new AcceptAny()}, null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no TLS context", e);
        }
    }

    private static String bare(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    private static InetAddress literal(String text) {
        try {
            return InetAddress.getByName(text);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("not an address literal: " + text, e);
        }
    }

    private static List<InetAddress> resolve(String host, Duration timeout) {
        CompletableFuture<List<InetAddress>> lookup = CompletableFuture.supplyAsync(() -> {
            try {
                return List.of(InetAddress.getAllByName(host));
            } catch (UnknownHostException e) {
                return new ArrayList<>();
            }
        }, task -> Thread.ofVirtual().name("connector-resolve").start(task));
        try {
            return lookup.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException e) {
            lookup.cancel(true);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // the socket never connected
        }
    }

    private static final class AcceptAny extends X509ExtendedTrustManager {

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, javax.net.ssl.SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, javax.net.ssl.SSLEngine engine) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
