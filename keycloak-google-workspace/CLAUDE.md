# CLAUDE.md: keycloak-google-workspace

Module of keycloak-extensions; build commands and the release process are in the root CLAUDE.md.

## Architecture

Two providers in one jar, registered in `META-INF/services/org.keycloak.storage.UserStorageProviderFactory`. They are
user storage providers only for what comes with that SPI: the form, "Sync all users", the periodic scheduling and the
cluster lock (`UserStorageSyncTask`). `NoLookupProvider` has no capability interface, so it is never asked for users,
and no user ever gets a federation link to it.

- `AbstractSyncFactory`: common settings, `sync`/`syncSince` (both full), config validation
  (`ComponentValidationException("googleWorkspaceMessage", text)`, message `{0}`), transactions in batches of 100 with a
  one-by-one retry of a failed batch. Exceptions are turned into a report: `UserStorageSyncTask` would swallow them and
  show "0 users added" as success. Own `running` set, as Keycloak's lock lasts only 30 s without a period.
- `SyncReport` extends `SynchronizationResult`: `isIgnored()` is true for dry runs and runs with problems, because the
  admin console shows `status` (in yellow) only for ignored results. Side effect: such runs do not update "last sync".
- `google/`: `ServiceAccountKey` (JWT bearer assertion; messages never quote the file, its path is chosen by a realm
  admin) and `GoogleDirectory` (`SimpleHttp`, i.e. Keycloak's proxy/truststore settings; paging; backoff for 429, 5xx
  and rate limit 403s). `GoogleException#unavailable` stops the whole run, other errors only concern one group.
- `group/`: `GroupMapping` (parser) and `MembershipPlan` (diff + safeguard) are pure; `GroupSyncFactory` does the rest.
  Matching is by Google ID = `FederatedIdentityEntity.userId` of the realm. Members are only removed when all Google
  groups of a target were read completely. Users disabled in Keycloak are never added (keycloak-user-cleanup relies on
  it). "Approved large removals" lift the safeguard for one run and are then taken out of the component's config.
- `link/`: `LinkPlan` (pure) decides, `LinkSyncFactory` reads and writes. Replacing is remove + add in one transaction
  (`updateFederatedIdentity` does not change the ID), through `session.users()` for cache invalidation and events, after
  checking that the link is still the one the plan saw.

Bulk reads are JPQL on `FederatedIdentityEntity`, `UserGroupMembershipEntity`, `UserAttributeEntity`, `UserEntity`.
Membership changes go through `UserStoragePrivateUtil.userLocalStorage` + cache eviction: works for read-only LDAP
users and does not query LDAP for each of them.

`ChangeRecorder` writes every change as an admin event in the same transaction.

## Tests

`GroupSyncRulesTest` and `LinkPlanTest` are unit tests. `GoogleWorkspaceSyncTest` runs Keycloak in Testcontainers
against `FakeGoogle` (JDK `HttpServer` in the test JVM: signature and scope checks, pages of 2, nested groups, rate
limit). The server option `--spi-storage--<provider id>--api-url` points the providers to it; the token endpoint comes
from the key file. `-Dgoogleworkspace.it.keycloak=...` uses a running Keycloak, see the class comment.
