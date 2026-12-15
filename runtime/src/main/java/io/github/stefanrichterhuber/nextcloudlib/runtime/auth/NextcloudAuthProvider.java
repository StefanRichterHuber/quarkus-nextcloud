package io.github.stefanrichterhuber.nextcloudlib.runtime.auth;

import io.github.stefanrichterhuber.nextcloudlib.runtime.models.NextcloudUserCredentials;

/**
 * CDI Beans implementing this interface are used to provide location of the
 * nextcloud server and credentials for the current nextcloud user. Beans with
 * the {@link NextcloudAdmin} qualifier provide credentials with admin
 * privileges.
 * <p>
 * Implementations only provide the credentials to use by default. Within
 * {@link NextcloudCredentialsContext#runAs} (e.g. for webhook events with an
 * auth token) the bound credentials are returned instead.
 * </p>
 */
public interface NextcloudAuthProvider {
    public static final int STANDARD_PRIORITY = 1000;

    /**
     * Returns the {@link NextcloudUserCredentials} for the current user
     */
    NextcloudUserCredentials getCredentials();

    /**
     * Return the current user's login name. This is a convenience method that
     * delegates to {@link #getCredentials()}.
     * 
     * @return the nextcloud login name
     */
    default String getUser() {
        return getCredentials().loginName();
    }

    /**
     * Returns the current users nextcloud server url. This is a convenience method
     * that delegates to {@link #getCredentials()}.
     * 
     * @return the nextcloud server url
     */
    default String getServer() {
        return getCredentials().server();
    }

}
