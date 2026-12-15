package io.github.stefanrichterhuber.nextcloudlib.runtime.auth;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import org.eclipse.microprofile.context.spi.ThreadContextController;
import org.eclipse.microprofile.context.spi.ThreadContextProvider;
import org.eclipse.microprofile.context.spi.ThreadContextSnapshot;

import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InjectableContext.ContextState;
import io.quarkus.arc.ManagedContext;

/**
 * Runs code with given Nextcloud credentials.
 * <p>
 * Within {@link #runAs} / {@link #callAs} and for tasks of an {@link #executor}
 * all Nextcloud services act with the given credentials: every
 * {@link NextcloudAuthProvider} (including custom ones) returns them instead of
 * its own credentials. User credentials apply to the default
 * {@link NextcloudAuthProvider}, admin credentials to the {@link NextcloudAdmin}
 * qualified one. A {@code null} value keeps the credentials currently bound
 * (or the provider's own credentials, if none are bound).
 * </p>
 * <p>
 * Each call runs in a new CDI request context, so request scoped beans (like
 * the WebDAV client) are created for the given credentials. A request context
 * active before is restored afterwards.
 * </p>
 * <p>
 * The credentials are propagated by MicroProfile Context Propagation to tasks
 * of a {@code ManagedExecutor} or {@code ThreadContext} and to Mutiny pipelines
 * assembled within the call. The request context of the call, however, ends
 * with it, and request scoped beans fail in tasks still running then. Run
 * asynchronous work outliving the call on an {@link #executor}, which starts
 * a request context for each task:
 * </p>
 *
 * <pre>{@code
 * NextcloudCredentialsContext.runAs(credentials, () -> fileService.listFiles("/"));
 *
 * // Within the call: tasks run with the credentials bound now
 * Executor executor = NextcloudCredentialsContext.executor(managedExecutor);
 *
 * // Run tasks with the credentials of the current user, e.g. in a background job
 * Executor executor = NextcloudCredentialsContext.executor(pool, authProvider.getCredentials());
 * }</pre>
 */
public final class NextcloudCredentialsContext {

    /**
     * Credentials bound to the current thread
     *
     * @param user  Credentials returned by the default {@link NextcloudAuthProvider},
     *              {@code null} to use its own credentials
     * @param admin Credentials returned by the {@link NextcloudAdmin}
     *              {@link NextcloudAuthProvider}, {@code null} to use its own
     *              credentials
     */
    public record Binding(NextcloudUserCredentials user, NextcloudUserCredentials admin) {
        /**
         * @return a binding with the given non-null credentials replacing the ones of
         *         this binding
         */
        Binding with(NextcloudUserCredentials user, NextcloudUserCredentials admin) {
            return new Binding(user != null ? user : this.user, admin != null ? admin : this.admin);
        }
    }

    private static final Binding EMPTY = new Binding(null, null);

    private static final ThreadLocal<Binding> BINDING = new ThreadLocal<>();

    private NextcloudCredentialsContext() {
    }

    /**
     * @return the credentials bound to the current thread, empty if none are bound
     */
    public static Optional<Binding> current() {
        return Optional.ofNullable(BINDING.get());
    }

    /**
     * Runs the task with the given user credentials, see the class documentation.
     *
     * @param user Credentials of the user, {@code null} to keep the current ones
     * @param task Task to run
     */
    public static void runAs(NextcloudUserCredentials user, Runnable task) {
        runAs(user, null, task);
    }

    /**
     * Runs the task with the given user and admin credentials, see the class
     * documentation.
     *
     * @param user  Credentials of the user, {@code null} to keep the current ones
     * @param admin Credentials of the admin, {@code null} to keep the current ones
     * @param task  Task to run
     */
    public static void runAs(NextcloudUserCredentials user, NextcloudUserCredentials admin, Runnable task) {
        Objects.requireNonNull(task);
        try {
            callWith(bindingWith(user, admin), () -> {
                task.run();
                return null;
            });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // Not possible, a Runnable throws no checked exceptions
            throw new CompletionException(e);
        }
    }

    /**
     * Calls the task with the given user credentials, see the class documentation.
     *
     * @param user Credentials of the user, {@code null} to keep the current ones
     * @param task Task to call
     * @return the result of the task
     * @throws Exception thrown by the task
     */
    public static <T> T callAs(NextcloudUserCredentials user, Callable<T> task) throws Exception {
        return callAs(user, null, task);
    }

    /**
     * Calls the task with the given user and admin credentials, see the class
     * documentation.
     *
     * @param user  Credentials of the user, {@code null} to keep the current ones
     * @param admin Credentials of the admin, {@code null} to keep the current ones
     * @param task  Task to call
     * @return the result of the task
     * @throws Exception thrown by the task
     */
    public static <T> T callAs(NextcloudUserCredentials user, NextcloudUserCredentials admin, Callable<T> task)
            throws Exception {
        return callWith(bindingWith(user, admin), Objects.requireNonNull(task));
    }

    /**
     * Creates an executor running each task of the delegate in a new request
     * context with the credentials currently bound (or the providers' own
     * credentials, if none are bound).
     *
     * @param delegate Executor to actually run the tasks
     * @return the executor
     */
    public static Executor executor(Executor delegate) {
        return executor(delegate, null, null);
    }

    /**
     * Creates an executor running each task of the delegate like
     * {@link #runAs(NextcloudUserCredentials, Runnable)}.
     *
     * @param delegate Executor to actually run the tasks
     * @param user     Credentials of the user, {@code null} to keep the ones bound
     *                 when this method is called
     * @return the executor
     */
    public static Executor executor(Executor delegate, NextcloudUserCredentials user) {
        return executor(delegate, user, null);
    }

    /**
     * Creates an executor running each task of the delegate like
     * {@link #runAs(NextcloudUserCredentials, NextcloudUserCredentials, Runnable)}.
     *
     * @param delegate Executor to actually run the tasks
     * @param user     Credentials of the user, {@code null} to keep the ones bound
     *                 when this method is called
     * @param admin    Credentials of the admin, {@code null} to keep the ones
     *                 bound when this method is called
     * @return the executor
     */
    public static Executor executor(Executor delegate, NextcloudUserCredentials user,
            NextcloudUserCredentials admin) {
        Objects.requireNonNull(delegate);
        // Resolved now: the tasks run on other threads, with other bindings
        final Binding binding = bindingWith(user, admin);
        return command -> {
            Objects.requireNonNull(command);
            delegate.execute(() -> {
                try {
                    callWith(binding, () -> {
                        command.run();
                        return null;
                    });
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
        };
    }

    /**
     * @return the current binding with the non-null parts replaced, {@code null} if
     *         nothing is bound at all
     */
    private static Binding bindingWith(NextcloudUserCredentials user, NextcloudUserCredentials admin) {
        final Binding binding = BINDING.get();
        final Binding result = (binding != null ? binding : EMPTY).with(user, admin);
        return result.equals(EMPTY) ? null : result;
    }

    /**
     * Calls the task with the given binding in a new request context. The binding
     * and request context of the thread are restored afterwards.
     */
    private static <T> T callWith(Binding binding, Callable<T> task) throws Exception {
        final Binding previousBinding = BINDING.get();
        final ArcContainer container = Arc.container();
        // Without a container (e.g. plain unit tests) there is no request context
        final ManagedContext requestContext = container != null ? container.requestContext() : null;
        final ContextState previousState = requestContext != null ? requestContext.getStateIfActive() : null;

        set(binding);
        if (requestContext != null) {
            // Overwrites an active state, which is restored afterwards
            requestContext.activate();
        }
        try {
            return task.call();
        } finally {
            try {
                if (requestContext != null) {
                    if (previousState != null) {
                        requestContext.destroy();
                        requestContext.activate(previousState.isValid() ? previousState : null);
                    } else {
                        requestContext.terminate();
                    }
                }
            } finally {
                set(previousBinding);
            }
        }
    }

    private static void set(Binding binding) {
        if (binding == null) {
            BINDING.remove();
        } else {
            BINDING.set(binding);
        }
    }

    /**
     * Propagates the credentials bound by {@link NextcloudCredentialsContext} with
     * MicroProfile Context Propagation (registered as service, used by Quarkus for
     * {@code ManagedExecutor}s, {@code ThreadContext}s and Mutiny). Only the
     * binding itself is propagated, it does not start a request context.
     */
    public static final class CredentialsThreadContextProvider implements ThreadContextProvider {
        /** Context type, e.g. to configure which contexts a ManagedExecutor propagates */
        public static final String TYPE = "Nextcloud";

        @Override
        public ThreadContextSnapshot currentContext(Map<String, String> props) {
            final Binding captured = BINDING.get();
            return () -> begin(captured);
        }

        @Override
        public ThreadContextSnapshot clearedContext(Map<String, String> props) {
            return () -> begin(null);
        }

        @Override
        public String getThreadContextType() {
            return TYPE;
        }

        private static ThreadContextController begin(Binding binding) {
            final Binding previous = BINDING.get();
            set(binding);
            return () -> set(previous);
        }
    }
}
