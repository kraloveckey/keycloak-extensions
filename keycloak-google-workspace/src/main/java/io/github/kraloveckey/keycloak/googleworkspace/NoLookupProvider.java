package io.github.kraloveckey.keycloak.googleworkspace;

import org.keycloak.storage.UserStorageProvider;

/**
 * Has no lookup or credential capability, so Keycloak never asks it for users: the providers of this extension are
 * user storage providers only for their form, the "Sync" actions and the periodic scheduling.
 */
public class NoLookupProvider implements UserStorageProvider {

	@Override
	public void close() {
		// stateless
	}
}
