package io.github.stefanrichterhuber.nextcloudlib.runtime.util;

import java.util.Objects;
import java.util.concurrent.Executor;

import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudAdmin;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudAuthProvider;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudCredentialsContext;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials;

/**
 * Wraps an existing executor and runs each task in a new request context with
 * the given credentials:
 * <ul>
 * <li>user credentials are returned by the default
 * {@link NextcloudAuthProvider}</li>
 * <li>admin credentials are returned by the {@link NextcloudAdmin} qualified
 * {@link NextcloudAuthProvider}</li>
 * </ul>
 * Credentials given as {@code null} are not passed, see
 * {@link NextcloudCredentialsContext#executor(Executor, NextcloudUserCredentials, NextcloudUserCredentials)}.
 *
 * @deprecated Bridge for existing code. Use
 *             {@link NextcloudCredentialsContext#executor(Executor, NextcloudUserCredentials, NextcloudUserCredentials)}
 *             instead.
 */
@Deprecated(since = "4.0.0")
public final class CredentialsAwareRequestScopedExecutor implements Executor {

    private final Executor delegate;
    private final NextcloudUserCredentials userCredentials;
    private final NextcloudUserCredentials adminCredentials;
    /** Runs the tasks on the delegate with the credentials */
    private final Executor executor;

    /**
     * Creates a new CredentialsAwareRequestScopedExecutor and propagates the given
     * user credentials into the execution context
     *
     * @param delegate        Executor to actually execute the code
     * @param userCredentials User level credentials to pass (null value is allowed,
     *                        no new credentials will be passed)
     */
    public CredentialsAwareRequestScopedExecutor(Executor delegate, NextcloudUserCredentials userCredentials) {
        this(delegate, userCredentials, null);
    }

    /**
     * Creates a new CredentialsAwareRequestScopedExecutor and propagates the given
     * user and admin credentials into the execution context
     *
     * @param delegate         Executor to actually execute the code
     * @param userCredentials  User-level credentials to pass (null value is
     *                         allowed, no new credentials will be passed)
     * @param adminCredentials Admin-level credentials to pass (null value is
     *                         allowed, no new credentials will be passed)
     */
    public CredentialsAwareRequestScopedExecutor(Executor delegate, NextcloudUserCredentials userCredentials,
            NextcloudUserCredentials adminCredentials) {
        if (delegate instanceof CredentialsAwareRequestScopedExecutor ce) {
            // Credentials not given are taken from the inner executor. Simply delegating to
            // it would lose them, since the binding of the outer executor wins.
            delegate = ce.delegate;
            adminCredentials = adminCredentials != null ? adminCredentials : ce.adminCredentials;
            userCredentials = userCredentials != null ? userCredentials : ce.userCredentials;
        }
        this.delegate = Objects.requireNonNull(delegate);
        this.userCredentials = userCredentials;
        this.adminCredentials = adminCredentials;
        this.executor = NextcloudCredentialsContext.executor(delegate, userCredentials, adminCredentials);
    }

    @Override
    public void execute(Runnable command) {
        executor.execute(command);
    }
}
