package io.github.kraloveckey.keycloak.usercleanup;

import org.keycloak.storage.UserStorageProvider;

/**
 * Has no lookup or credential capability, so Keycloak never asks it for users: this is
 * a user storage provider only for its form, the "Sync" actions and the periodic scheduling.
 */
public class NoLookupProvider implements UserStorageProvider {

	@Override
	public void close() {
		// stateless
	}
}
