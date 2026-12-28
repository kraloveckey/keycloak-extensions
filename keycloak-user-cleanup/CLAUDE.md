# CLAUDE.md: keycloak-user-cleanup

Module of keycloak-extensions; build commands and the release process are in the root CLAUDE.md.

- `UserCleanupFactory`: `UserStorageProviderFactory` + `ImportSynchronization` for the form, "Sync all users", schedule and
  cluster lock, like keycloak-google-workspace (`NoLookupProvider`, no user is ever linked to it). Reads in bulk with JPQL,
  changes through `UserStoragePrivateUtil.userLocalStorage` + cache eviction, 100 users per transaction, a failed batch one
  by one.
- `CleanupPlan` (pure, unit-tested): what a user loses given what to keep.
- `CleanupReport`: `isIgnored()` for dry runs and problems, as the admin console only shows `status` for those; cleaned
  users count as "updated" because "removed" would read as deleted.
- LDAP is asked through the provider's `ImportedUserValidation#validate` directly. Do not use `session.users()` for it:
  that deletes users who are gone from LDAP. The provider instance has to be in the session attribute named like the
  component ID, LDAP mappers look for it there.
- Every cleanup writes an admin event straight to the `EventStoreProvider` (there is no `AdminAuth` in a background task),
  with details `source` = provider ID.
- `-Dusercleanup.it.keycloak=...` runs the integration test against a running Keycloak.
