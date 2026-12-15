package io.github.stefanrichterhuber.nextcloudlib.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import org.eclipse.microprofile.context.ManagedExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudAdmin;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudAuthProvider;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudCredentialsContext;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials.Mode;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.test.QuarkusExtensionTest;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;

/**
 * Credentials bound by {@link NextcloudCredentialsContext} in a Quarkus
 * application: returned by the auth providers, propagated by context
 * propagation and isolated in their own request context.
 */
public class NextcloudCredentialsContextTest {

    @RegisterExtension
    static final QuarkusExtensionTest config = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClasses(RequestState.class))
            // An external instance (not contacted), so no dev service is started
            .overrideConfigKey("nextcloud.url", "http://localhost:1")
            .overrideConfigKey("nextcloud.user", "configured-user")
            .overrideConfigKey("nextcloud.password", "configured-secret");

    private static final NextcloudUserCredentials USER = creds("bound-user");
    private static final NextcloudUserCredentials ADMIN = creds("bound-admin");

    @Inject
    NextcloudAuthProvider authProvider;

    @Inject
    @NextcloudAdmin
    NextcloudAuthProvider adminAuthProvider;

    @Inject
    ManagedExecutor managedExecutor;

    @Inject
    RequestState requestState;

    private static NextcloudUserCredentials creds(String user) {
        return new NextcloudUserCredentials(user, "secret", "http://bound", Mode.APP_PASSWORD);
    }

    @RequestScoped
    public static class RequestState {
        private final String id = UUID.randomUUID().toString();

        public String id() {
            return id;
        }
    }

    @Test
    public void providersReturnBoundCredentials() throws Exception {
        // Without binding the providers return their own credentials
        assertEquals("configured-user", NextcloudCredentialsContext.callAs(null, authProvider::getUser));

        NextcloudCredentialsContext.runAs(USER, ADMIN, () -> {
            assertEquals(USER, authProvider.getCredentials());
            assertEquals("bound-user", authProvider.getUser());
            assertEquals("http://bound", authProvider.getServer());
            assertEquals(ADMIN, adminAuthProvider.getCredentials());
            assertEquals("bound-admin", adminAuthProvider.getUser());
        });

        // Only the user is bound: the admin provider returns its own credentials
        NextcloudCredentialsContext.runAs(USER, () -> assertEquals("configured-user", adminAuthProvider.getUser()));
    }

    @Test
    public void managedExecutorPropagatesBinding() throws Exception {
        final CompletableFuture<String> user = NextcloudCredentialsContext.callAs(USER,
                () -> managedExecutor.supplyAsync(
                        () -> NextcloudCredentialsContext.current().map(b -> b.user().loginName()).orElse(null)));
        assertEquals("bound-user", user.get(10, TimeUnit.SECONDS));
    }

    @Test
    public void wrappedExecutorWorksAfterRequestContextEnded() throws Exception {
        final CountDownLatch callEnded = new CountDownLatch(1);
        final Executor[] executor = new Executor[1];
        // Task started within the call, still running when its request context ends
        final CompletableFuture<String> running = NextcloudCredentialsContext.callAs(USER, () -> {
            executor[0] = NextcloudCredentialsContext.executor(managedExecutor);
            return CompletableFuture.supplyAsync(() -> {
                try {
                    callEnded.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return authProvider.getUser();
            }, executor[0]);
        });
        callEnded.countDown();
        assertEquals("bound-user", running.get(10, TimeUnit.SECONDS));

        // Task started after the call ended
        assertEquals("bound-user",
                CompletableFuture.supplyAsync(authProvider::getUser, executor[0]).get(10, TimeUnit.SECONDS));
    }

    @Test
    public void mutinyPropagatesBinding() throws Exception {
        final Uni<String> user = NextcloudCredentialsContext.callAs(USER, () -> Uni.createFrom().item("ignored")
                .emitOn(Infrastructure.getDefaultExecutor())
                .map(i -> NextcloudCredentialsContext.current().map(b -> b.user().loginName()).orElse(null)));
        // Subscribed outside of runAs
        assertEquals("bound-user", user.await().atMost(Duration.ofSeconds(10)));
    }

    @Test
    public void runAsUsesOwnRequestContextAndRestoresOuter() throws Exception {
        final ManagedContext requestContext = Arc.container().requestContext();
        requestContext.activate();
        try {
            final String outer = requestState.id();
            final String inner = NextcloudCredentialsContext.callAs(USER, requestState::id);
            assertNotEquals(outer, inner);
            assertEquals(outer, requestState.id());
        } finally {
            requestContext.terminate();
        }
    }
}
