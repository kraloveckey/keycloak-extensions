# CLAUDE.md: keycloak-event-notification

Module of keycloak-extensions; build commands and the release process are in the root CLAUDE.md.

- `EventNotificationTab` (`UiTabProvider`, path `/:realm/realm-settings/:tab`): the form, stored as a component of the realm;
  validates, sends the test e-mail, schedules `NotificationTask` on `PostMigrationEvent` with
  `ClusterAwareScheduledTaskRunner`. No `EventListenerProvider`: saved events are read, so nothing depends on memory.
- `NotificationTask`: per realm, events after `eventNotificationPosition` (component config, declared as type `hidden`) up
  to a few seconds ago (events become visible when their transaction ends). The position is stored after an e-mail was
  accepted. `realm.updateComponent` calls `validateConfiguration` again, the session attribute `OWN_UPDATE` marks that.
- `Settings` (parsing), `Representation` (names, masking), `Entry#due`, `NotificationTask#complete`: pure, unit-tested.
- `EntryFactory`: IDs to names, users only from local storage (never ask LDAP from here).
- HTML template: FreeMarker escapes automatically, do not add `?no_esc`.
- Admin console: a `MultivaluedList` with a default value cannot be saved (nested array), so "Urgent changes" is a
  `MultivaluedString`.
- `EventNotificationTest` uses `FakeSmtp` and a period of 1 s (`--spi-ui-tab--event-notification--period-seconds`).
  `-Deventnotification.it.keycloak=...` runs it against a running Keycloak, see the class comment.
