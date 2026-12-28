# CLAUDE.md: keycloak-group-rules

Module of keycloak-extensions; build commands and the release process are in the root CLAUDE.md.

- `GroupRulesFactory`: `UserStorageProviderFactory` + `ImportSynchronization` for form, button and schedule, like
  keycloak-user-cleanup. Reads users, attributes and memberships in bulk (JPQL), evaluates in memory, changes through
  `UserStoragePrivateUtil.userLocalStorage` + cache eviction, 100 per transaction, a failed batch one by one.
- `Rule` (pure, `RuleTest`): parser and evaluation. The parser splits at `and` only before a known condition word, so values
  may contain "and".
- A rule with a missing group is skipped, never evaluated: `not group /X` would be true for everybody.
- `ChangeRecorder` and `SyncReport` are copies of those in keycloak-google-workspace (every module is one self-contained jar).
- `GroupRulesSyncTest`: Testcontainers, or `-Dgrouprules.it.keycloak=...` for a running Keycloak.
