package pl.aiwcorpo.mcp.connector.tls;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import pl.aiwcorpo.mcp.connector.address.AddressRule;

/**
 * A foreign server for the tests: an HTTPS or plain HTTP listener on a private address of the host. Loopback would never pass the address
 * rule, so a test that needs a reachable server binds the address of a network interface instead.
 */
public final class ForeignStub implements AutoCloseable {

    private final HttpServer server;
    private final String address;

    private ForeignStub(HttpServer server, String address) {
        this.server = server;
        this.address = address;
    }

    /** A private IPv4 address of this host that the address rule allows, or empty on a machine with none. */
    public static Optional<String> privateAddress() {
        AddressRule rule = new AddressRule(List.of());
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp()) {
                    continue;
                }
                for (InetAddress candidate : Collections.list(network.getInetAddresses())) {
                    if (candidate instanceof Inet4Address && rule.decide(candidate.getHostAddress()).allowed()) {
                        return Optional.of(candidate.getHostAddress());
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Optional.empty();
    }

    public static ForeignStub https(String bindAddress, Path store) {
        try {
            HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName(bindAddress), 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(TestCertificates.serverContext(store)));
            return started(server, bindAddress);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static ForeignStub plain(String bindAddress) {
        try {
            return started(HttpServer.create(new InetSocketAddress(InetAddress.getByName(bindAddress), 0), 0), bindAddress);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static ForeignStub started(HttpServer server, String address) {
        server.createContext("/", exchange -> {
            byte[] body = "ok".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return new ForeignStub(server, address);
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String host() {
        return address;
    }

    public String url(String scheme) {
        return scheme + "://" + address + ":" + port() + "/mcp";
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
