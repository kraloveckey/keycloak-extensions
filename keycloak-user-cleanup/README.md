# keycloak-user-cleanup

Part of [keycloak-extensions](../README.md).

When somebody leaves, their account is disabled, but their roles, groups and identity provider links stay. If the account
is enabled again years later, all of it is back. This extension takes them away from disabled users, by hand or
periodically, and leaves the realm's defaults in place.

It adds the provider `disabled-user-cleanup` under **User federation**, only because Keycloak has a form, a button and a
schedule there. It never answers user lookups or sign-ins and never deletes users.

## Settings

**User federation > Add Disabled-user-cleanup providers**

| Setting | Meaning |
|---|---|
| Ask LDAP | On by default. Also treat users as disabled who are enabled in Keycloak's database but disabled in LDAP, or gone from it. See below. |
| Remove roles | Realm and client roles granted directly. |
| Remove from groups | Direct memberships. |
| Remove identity provider links | Links to Google etc. |
| Roles to keep | One per line: `role` or `client-id/role`. |
| Groups to keep | Paths, one per line: `/Archive`. |
| Users to leave alone | Usernames. |
| Days to wait | Default 3: a user is cleaned up that many days after a run first saw them disabled, `0` at once; the time is kept in the user attribute `user-cleanup.disabled-since`. |
| Largest number of users | Safeguard, default 50: if more users would lose something in one run, nobody is cleaned up and the run reports it. |
| Give missing default role | Off by default. Gives the realm's default role to enabled users who do not have it. |
| Dry run | On by default: only reports. |

What always stays:

- the realm's default role (`default-roles-<realm>`) and every realm or client role inside it, e.g. `offline_access` or
  `account/manage-account`, also if granted directly;
- the realm's default groups;
- service accounts, and everybody who is enabled.

## Who counts as disabled

- Users with **Enabled** off in Keycloak.
- With **Ask LDAP**, users of a federation provider that says so when asked, one query per user:
  - gone from LDAP;
  - disabled in Active Directory: the mapper `msad-user-account-control-mapper` of the LDAP provider reads
    `userAccountControl`, where the bit 2 (`ACCOUNTDISABLE`) means disabled. Keycloak adds this mapper to new providers with
    the vendor "Active Directory". If it is missing, the run says so.

  They are disabled in Keycloak's database as well, so that other extensions see it. Once they are enabled in LDAP, the
  next LDAP sync enables them again.

**Not** counted are users locked out by brute force protection. A temporary lockout does not disable a user at all. A
permanent one does; these users keep their roles and groups and the run only mentions their number. They are cleaned up
once they are gone from LDAP.

If LDAP cannot be reached, its users are left alone and the run reports it. Asking LDAP never deletes a user, unlike
Keycloak's own lookup of a user who is gone from LDAP.

## If LDAP breaks

A server that is down, slow or refuses the login is recognized, its users are left alone. A server that answers but does not
show its users (wrong **Users DN** or filter, a domain controller that is still starting, an account that may no longer read)
looks as if everybody had left. Two settings protect against that:

- **Largest number of users** stops the run if suddenly many are gone.
- **Days to wait** (default 3) only cleans up who is gone or disabled in every run for that long. Whoever is back in
  between starts anew.

Also turn **Remove invalid users during searches** off in the LDAP provider: with it, Keycloak itself deletes users such a
server does not show, with ID, roles, groups and links, without any limit.

## Use

1. Save with **Dry run** on, then **Action > Sync all users**. The yellow message shows the number, the server log shows
   for every user what would go (with **Days to wait** at 0, otherwise nobody is due yet):
   `Dry run: disabled user 'jdoe' (...) would lose roles [auditor, app/editor], groups [/Staff/HR], links [google]`.
2. The first run usually has more users than the limit allows. Check the list, raise **Largest number of users**, turn
   **Dry run** off, save, sync, and lower the limit again.
3. Turn on **Periodic full sync**, e.g. `86400` seconds. Leave "Periodic changed users sync" off, it does the same.

The green message counts cleaned users as "updated". **Unlink users** and **Remove imported** in the same menu are
Keycloak's and do nothing here.

## Looking up what was removed

Every cleanup is logged. If the realm saves admin events, it is an event too: `UPDATE` of `users/<id>`. With "Include
representation" on it lists `removedRoles`, `removedGroups` and `removedIdentityProviderLinks`, for as long as the realm
keeps its events. Nothing is restored automatically.

## Together with other syncs

- [keycloak-google-workspace](../keycloak-google-workspace/README.md) does not add disabled users to groups and does not
  link them, so the two do not undo each other's work.
- An LDAP group mapper or a script that fills groups without looking at **Enabled** adds the user again.
- Roles a user has through a group go with the membership.

## Tests

`CleanupPlanTest` is a unit test, `UserCleanupTest` runs Keycloak in Testcontainers. The LDAP check is not covered by
them; it was tried by hand with OpenLDAP and a `userAccountControl` attribute.
