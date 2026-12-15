package io.github.stefanrichterhuber.nextcloudlib.runtime.auth.impl;

import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudAuthProvider;
import io.github.stefanrichterhuber.nextcloudlib.runtime.auth.NextcloudCredentialsContext;
import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials;
import jakarta.annotation.Priority;
import jakarta.decorator.Decorator;
import jakarta.decorator.Delegate;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;

/**
 * Makes every (default) {@link NextcloudAuthProvider} (including custom
 * ones) return the user credentials bound by {@link NextcloudCredentialsContext}
 * instead of its own ones. Does not apply to providers created by producer
 * methods.
 */
@Decorator
@Priority(Interceptor.Priority.LIBRARY_BEFORE)
public class BoundCredentialsDecorator implements NextcloudAuthProvider {

    @Inject
    @Delegate
    NextcloudAuthProvider delegate;

    @Override
    public NextcloudUserCredentials getCredentials() {
        final NextcloudUserCredentials bound = NextcloudCredentialsContext.current()
                .map(NextcloudCredentialsContext.Binding::user)
                .orElse(null);
        return bound != null ? bound : delegate.getCredentials();
    }

    @Override
    public String getUser() {
        return getCredentials().loginName();
    }

    @Override
    public String getServer() {
        return getCredentials().server();
    }
}
