package io.github.stefanrichterhuber.nextcloudlib.runtime.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.eclipse.microprofile.context.spi.ThreadContextController;
import org.eclipse.microprofile.context.spi.ThreadContextSnapshot;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudCredentialsContext.Binding;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudCredentialsContext.CredentialsThreadContextProvider;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials.Mode;

/**
 * Binding and propagation without CDI container (no request context is
 * started)
 */
public class NextcloudCredentialsContextTest {
    private static final NextcloudUserCredentials USER = creds("user");
    private static final NextcloudUserCredentials OTHER = creds("other");
    private static final NextcloudUserCredentials ADMIN = creds("admin");

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    @AfterAll
    static void shutdown() {
        POOL.shutdown();
    }

    private static NextcloudUserCredentials creds(String user) {
        return new NextcloudUserCredentials(user, "secret", "http://localhost", Mode.APP_PASSWORD);
    }

    private static NextcloudUserCredentials user() {
        return NextcloudCredentialsContext.current().map(Binding::user).orElse(null);
    }

    private static NextcloudUserCredentials admin() {
        return NextcloudCredentialsContext.current().map(Binding::admin).orElse(null);
    }

    @Test
    public void nothingBoundOutside() {
        assertEquals(Optional.empty(), NextcloudCredentialsContext.current());
    }

    @Test
    public void runAsBindsAndRestores() throws Exception {
        NextcloudCredentialsContext.runAs(USER, ADMIN, () -> {
            assertSame(USER, user());
            assertSame(ADMIN, admin());
        });
        assertEquals(Optional.empty(), NextcloudCredentialsContext.current());
        assertSame(USER, NextcloudCredentialsContext.callAs(USER, NextcloudCredentialsContextTest::user));
    }

    @Test
    public void nestedCallsInheritAndRestore() {
        NextcloudCredentialsContext.runAs(USER, ADMIN, () -> {
            NextcloudCredentialsContext.runAs(OTHER, () -> {
                assertSame(OTHER, user());
                // Not given, so inherited
                assertSame(ADMIN, admin());
            });
            NextcloudCredentialsContext.runAs(null, OTHER, () -> {
                assertSame(USER, user());
                assertSame(OTHER, admin());
            });
            assertSame(USER, user());
            assertSame(ADMIN, admin());
        });
    }

    @Test
    public void restoredAfterException() {
        NextcloudCredentialsContext.runAs(USER, () -> {
            assertThrows(IllegalStateException.class, () -> NextcloudCredentialsContext.runAs(OTHER, () -> {
                throw new IllegalStateException("Failure");
            }));
            assertSame(USER, user());
        });
        assertThrows(Exception.class, () -> NextcloudCredentialsContext.callAs(USER, () -> {
            throw new Exception("Checked failure");
        }));
        assertEquals(Optional.empty(), NextcloudCredentialsContext.current());
    }

    @Test
    public void executorRunsTasksWithCredentials() {
        assertSame(USER, CompletableFuture
                .supplyAsync(NextcloudCredentialsContextTest::user, NextcloudCredentialsContext.executor(POOL, USER))
                .join());
        // Nothing leaks into the pool thread
        assertNull(CompletableFuture.supplyAsync(NextcloudCredentialsContextTest::user, POOL).join());
    }

    @Test
    public void executorKeepsCredentialsBoundAtCreation() {
        NextcloudCredentialsContext.runAs(USER, ADMIN, () -> {
            final var executor = NextcloudCredentialsContext.executor(POOL, OTHER);
            final Binding binding = CompletableFuture
                    .supplyAsync(() -> NextcloudCredentialsContext.current().orElseThrow(), executor).join();
            assertEquals(new Binding(OTHER, ADMIN), binding);

            assertEquals(new Binding(USER, ADMIN), CompletableFuture
                    .supplyAsync(() -> NextcloudCredentialsContext.current().orElseThrow(),
                            NextcloudCredentialsContext.executor(POOL))
                    .join());
        });
    }

    @Test
    public void providerPropagatesBinding() {
        final CredentialsThreadContextProvider provider = new CredentialsThreadContextProvider();
        assertEquals("Nextcloud", provider.getThreadContextType());

        final ThreadContextSnapshot[] holder = new ThreadContextSnapshot[1];
        NextcloudCredentialsContext.runAs(USER, () -> holder[0] = provider.currentContext(Map.of()));
        final ThreadContextSnapshot captured = holder[0];
        assertFalse(NextcloudCredentialsContext.current().isPresent());

        NextcloudCredentialsContext.runAs(OTHER, () -> {
            final ThreadContextController controller = captured.begin();
            assertSame(USER, user());
            controller.endContext();
            assertSame(OTHER, user());

            final ThreadContextController cleared = provider.clearedContext(Map.of()).begin();
            assertFalse(NextcloudCredentialsContext.current().isPresent());
            cleared.endContext();
            assertSame(OTHER, user());
        });
    }
}
