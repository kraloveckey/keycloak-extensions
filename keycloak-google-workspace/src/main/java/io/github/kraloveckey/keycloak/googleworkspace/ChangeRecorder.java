package io.github.kraloveckey.keycloak.googleworkspace;

import java.io.IOException;
import java.util.Map;

import org.keycloak.common.util.Time;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.util.JsonSerialization;

/**
 * Records what a sync changed as admin events, like the same change made in the admin console, with the provider as
 * "source". Written to the event store in the transaction of the change: either both are there or none.
 */
public final class ChangeRecorder {

	private final String source;

	public ChangeRecorder(String source) {
		this.source = source;
	}

	public void membership(KeycloakSession session, RealmModel realm, UserModel user, GroupModel group, boolean joined) {
		record(session, realm, joined ? OperationType.CREATE : OperationType.DELETE, ResourceType.GROUP_MEMBERSHIP,
				"users/" + user.getId() + "/groups/" + group.getId(), Map.of("id", group.getId(), "name", group.getName(),
						"path", KeycloakModelUtils.buildGroupPath(group), "member", user.getUsername()));
	}

	public void record(KeycloakSession session, RealmModel realm, OperationType operation, ResourceType type, String path,
			Map<String, ?> representation) {
		EventStoreProvider store = session.getProvider(EventStoreProvider.class);
		if (!realm.isAdminEventsEnabled() || store == null) {
			return;
		}
		AuthDetails actor = new AuthDetails();
		actor.setRealmId(realm.getId());
		AdminEvent event = new AdminEvent();
		event.setId(KeycloakModelUtils.generateId());
		event.setTime(Time.currentTimeMillis());
		event.setRealmId(realm.getId());
		event.setAuthDetails(actor);
		event.setOperationType(operation);
		event.setResourceType(type);
		event.setResourcePath(path);
		event.setDetails(Map.of("source", source));
		try {
			event.setRepresentation(JsonSerialization.writeValueAsString(representation));
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
		store.onEvent(event, realm.isAdminEventsDetailsEnabled());
	}
}
