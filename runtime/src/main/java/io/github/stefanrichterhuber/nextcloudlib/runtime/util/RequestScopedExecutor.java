package io.github.stefanrichterhuber.nextcloudlib.runtime.util;

import java.util.Objects;
import java.util.concurrent.Executor;

import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudCredentialsContext;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;

/**
 * Creates a new executor wrapping an existing one, but starting a request
 * context in the new thread (if none is active yet)
 *
 * @deprecated Use {@link NextcloudCredentialsContext#executor(Executor)} instead,
 *             which always starts a new request context.
 */
@Deprecated(since = "4.0.0")
public final class RequestScopedExecutor implements Executor {
    private final Executor delegate;

    public RequestScopedExecutor(final Executor delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }

    @Override
    public void execute(Runnable command) {
        delegate.execute(() -> {
            final ManagedContext ctx = Arc.container().requestContext();
            final boolean contextWasActive = ctx.isActive();

            if (!contextWasActive) {
                ctx.activate();
            }
            try {
                command.run();
            } finally {
                if (!contextWasActive) {
                    ctx.deactivate();
                    ctx.terminate();
                }
            }
        });
    }
}
