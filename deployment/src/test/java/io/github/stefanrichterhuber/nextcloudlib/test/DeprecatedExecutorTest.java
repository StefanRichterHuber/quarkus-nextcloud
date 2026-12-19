package io.github.stefanrichterhuber.nextcloudlib.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudAdmin;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudAuthProvider;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudCredentialsContext;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials.Mode;
import io.github.stefanrichterhuber.nextcloudlib.runtime.util.CredentialsAwareRequestScopedExecutor;
import io.github.stefanrichterhuber.nextcloudlib.runtime.util.RequestScopedExecutor;
import io.quarkus.arc.Arc;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

/**
 * The executors deprecated in favor of {@link NextcloudCredentialsContext} keep
 * working for existing code.
 */
@SuppressWarnings("deprecation")
public class DeprecatedExecutorTest {

    @RegisterExtension
    static final QuarkusExtensionTest config = new QuarkusExtensionTest()
            .withEmptyApplication()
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
    ScheduledExecutorService pool;

    @Inject
    Instance<CredentialsAwareRequestScopedExecutor> injected;

    @Inject
    @NextcloudAdmin
    Instance<CredentialsAwareRequestScopedExecutor> injectedAdmin;

    private static NextcloudUserCredentials creds(String user) {
        return new NextcloudUserCredentials(user, "secret", "http://bound", Mode.APP_PASSWORD);
    }

    /** @return "user/admin" as seen by a task of the executor */
    private String usersOn(Executor executor) throws Exception {
        return CompletableFuture.supplyAsync(() -> authProvider.getUser() + "/" + adminAuthProvider.getUser(), executor)
                .get(10, TimeUnit.SECONDS);
    }

    @Test
    public void passesCredentials() throws Exception {
        assertEquals("bound-user/configured-user", usersOn(new CredentialsAwareRequestScopedExecutor(pool, USER)));
        assertEquals("bound-user/bound-admin", usersOn(new CredentialsAwareRequestScopedExecutor(pool, USER, ADMIN)));
        assertEquals("configured-user/configured-user",
                usersOn(new CredentialsAwareRequestScopedExecutor(pool, null)));
    }

    @Test
    public void nestedExecutorKeepsInnerCredentials() throws Exception {
        final Executor inner = new CredentialsAwareRequestScopedExecutor(pool, creds("inner-user"), ADMIN);
        assertEquals("bound-user/bound-admin", usersOn(new CredentialsAwareRequestScopedExecutor(inner, USER)));
        assertEquals("inner-user/bound-admin", usersOn(new CredentialsAwareRequestScopedExecutor(inner, null)));
    }

    @Test
    public void injectedExecutorsKeepCurrentCredentials() throws Exception {
        final Executor[] executors = new Executor[2];
        NextcloudCredentialsContext.runAs(USER, ADMIN, () -> {
            executors[0] = injected.get();
            executors[1] = injectedAdmin.get();
        });
        // Used after the call ended
        assertTrue(usersOn(executors[0]).startsWith("bound-user/"));
        assertTrue(usersOn(executors[1]).endsWith("/bound-admin"));
    }

    @Test
    public void requestScopedExecutorStartsRequestContext() throws Exception {
        final Thread caller = Thread.currentThread();
        final CompletableFuture<Thread> thread = new CompletableFuture<>();
        final CompletableFuture<Boolean> active = new CompletableFuture<>();
        new RequestScopedExecutor(pool).execute(() -> {
            thread.complete(Thread.currentThread());
            active.complete(Arc.container().requestContext().isActive());
        });
        assertTrue(active.get(10, TimeUnit.SECONDS));
        assertNotEquals(caller, thread.get(10, TimeUnit.SECONDS));
    }
}
