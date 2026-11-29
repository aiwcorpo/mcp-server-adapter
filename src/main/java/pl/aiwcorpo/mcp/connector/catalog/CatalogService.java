package pl.aiwcorpo.mcp.connector.catalog;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import pl.aiwcorpo.mcp.connector.registry.ServerRuntime;

/**
 * Builds the catalogs in the background: at once after a configuration is accepted, then every 300 seconds, and every 30 seconds while a server has
 * none. A build runs on its own virtual thread and each server has at most one running, so a foreign server that does not answer cannot stall the
 * others or the push that asked for the build.
 */
public final class CatalogService implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CatalogService.class);

    static final Duration REFRESH = Duration.ofSeconds(300);
    static final Duration RETRY = Duration.ofSeconds(30);

    private final CatalogBuilder builder;
    private final InstantSource clock;
    private final ExecutorService builds = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("catalog-build-", 0).factory());
    private final ScheduledExecutorService timer;
    private final Map<String, Watch> watched = new ConcurrentHashMap<>();

    private static final class Watch {
        final ServerRuntime runtime;
        final AtomicBoolean running = new AtomicBoolean();
        volatile Instant nextAt;

        Watch(ServerRuntime runtime, Instant nextAt) {
            this.runtime = runtime;
            this.nextAt = nextAt;
        }
    }

    public CatalogService(CatalogBuilder builder, InstantSource clock) {
        this.builder = builder;
        this.clock = clock;
        this.timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "catalog-refresh");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
    }

    /** Starts a build of the runtime and keeps it fresh; the runtime it replaces for the same server is no longer built. */
    public void watch(ServerRuntime runtime) {
        Watch watch = new Watch(runtime, clock.instant());
        watched.put(runtime.config().serverId(), watch);
        start(watch);
    }

    public void forget(String serverId) {
        watched.remove(serverId);
    }

    void tick() {
        Instant now = clock.instant();
        for (Watch watch : watched.values()) {
            if (!now.isBefore(watch.nextAt)) {
                start(watch);
            }
        }
    }

    private void start(Watch watch) {
        if (!watch.running.compareAndSet(false, true)) {
            return;
        }
        try {
            builds.execute(() -> {
                try {
                    boolean built = builder.build(watch.runtime);
                    watch.nextAt = clock.instant().plus(built ? REFRESH : RETRY);
                } catch (RuntimeException ex) {
                    LOG.error("event=catalog_build_crashed exception={}", ex.getClass().getName());
                    watch.nextAt = clock.instant().plus(RETRY);
                } finally {
                    watch.running.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            watch.running.set(false);
        }
    }

    @Override
    public void close() {
        timer.shutdownNow();
        builds.shutdownNow();
    }
}
