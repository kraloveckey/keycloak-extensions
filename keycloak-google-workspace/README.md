# keycloak-google-workspace

Part of [keycloak-extensions](../README.md).

Keeps Keycloak in step with Google Workspace. Keycloak syncs groups from LDAP, but has nothing like it for an identity
provider: Google does not send groups when somebody signs in. This extension reads them from the Google Admin SDK
Directory API. It adds two providers under **User federation**; use one or both:

| Provider | What it does |
|---|---|
| `google-group-sync` | Makes the members of Keycloak groups those of Google groups, **nested groups included**. |
| `google-idp-link-sync` | Links Keycloak users to their Google account (the "Identity provider links" of a user). |

They are set up like an LDAP provider: a form, **Action > Sync all users**, **Periodic full sync**. In a cluster one
node does the work. They never answer user lookups or sign-ins, so they do not slow Keycloak down.

`google-group-sync` matches people by their Google user ID, which is stored in the link. If your users get their links
only when they first sign in, use `google-idp-link-sync` as well, so that people are in their groups before that.

## Set up Google

1. In the Google Cloud console choose or create a project and enable the **Admin SDK API**.
2. Create a **service account** without any role in the project, and a **JSON key** for it. Note its numeric client ID.
3. In the Google Admin console, **Security > Access and data control > API controls > Domain-wide delegation**, add the
   client ID with the read-only scopes you need:

   | Scope | Needed for |
   |---|---|
   | `https://www.googleapis.com/auth/admin.directory.group.member.readonly` | `google-group-sync` |
   | `https://www.googleapis.com/auth/admin.directory.group.readonly` | `google-group-sync` with a pattern |
   | `https://www.googleapis.com/auth/admin.directory.user.readonly` | `google-idp-link-sync` |

4. Choose the administrator the service account acts for. A dedicated account with a custom admin role that may only
   read users and groups is enough.
5. Copy the key file to every Keycloak node, readable only by the user Keycloak runs as:

   ```sh
   install -o keycloak -g keycloak -m 400 google-key.json /opt/keycloak/conf/google-key.json
   ```

Keycloak stores the path, never the key. Keep in mind that whoever may edit the realm's user federation can use any
key file Keycloak can read.

## Group sync

**User federation > Add Google-group-sync providers**

| Setting | Meaning |
|---|---|
| Service account key file | Path from step 5. |
| Workspace administrator | Address from step 4. |
| Identity provider alias | The realm's Google identity provider, default `google`. |
| Mail attribute | User attribute with the Google address, if you have one. Only used to keep members without a link, see below. |
| Group mappings | One per line: `hr@example.com = /Staff/HR`. The Keycloak group has to exist. Several Google groups may feed one Keycloak group, their members are combined. |
| Pattern for further groups | Regular expression for the whole address, e.g. `kc-.*@example\.com`. Every Google group that matches gets its own Keycloak group, created automatically. Mapped groups are left out. |
| Parent group | Existing group under which the pattern creates groups, e.g. `/Google`. |
| Name of created groups | `name before @` or `whole address`. |
| Largest removal, % | Safeguard, default 20: if a run would remove more than this share of a group, it removes nobody from it and reports the group. `100` turns it off. |
| Removals always allowed | Default 5: up to that many removals per group are done whatever the percentage, or small groups would never shrink. |
| Approved large removals | Keycloak groups (`/Staff/HR`) that may shrink beyond the limit in the next sync. The entry disappears once it was used. |
| Dry run | On by default: only reports what would change. |

How it works:

- **Google decides.** Members who are not in the Google group are removed, also those added by hand. Do not sync a
  group that something else fills, such as an LDAP group mapper.
- **Nested groups** are resolved by Google (`includeDerivedMembership`). Google needs up to 10 minutes to show a change
  in a nested group. Suspended accounts do not count as members.
- **Nobody is removed when in doubt**: if one page of one Google group cannot be read, or the group contains "all users
  of the organization" (whom Google does not list), the run only adds.
- **Members without a link** cannot be matched by ID. They stay if their address (mail attribute, else e-mail) is in
  the Google group, so losing a link does not cost anybody their access.
- **Disabled Keycloak users are not added** to groups, so the sync does not undo a cleanup such as
  [keycloak-user-cleanup](../keycloak-user-cleanup/README.md).
- **People without a Keycloak user** are counted and skipped. The sync never creates users.
- Groups created by the pattern remember the Google group's ID in the attribute `google-group-id`: a new address in
  Google does not create a second group. When the Google group disappears, the Keycloak group is reported and left as
  it is, **with its members**; delete it yourself.
- A group with the wanted name that was not created by the pattern is never taken over. Map it explicitly.

## Link sync

**User federation > Add Google-idp-link-sync providers**. Google settings and dry run as above, and:

| Setting | Meaning |
|---|---|
| Mail attribute | User attribute with the Google address, e.g. filled by an LDAP mapper. |
| Use the e-mail | When the attribute is empty, look for the user's e-mail. |
| Only LDAP / federated users | On by default. Turn it off only if local users cannot choose their own e-mail: a link lets the owner of the Google account sign in as the user. |
| Replace wrong links | When the attribute points to another Google account than the present link, replace the link. |

How it works:

- The whole Google directory is read, then compared with all enabled users of the realm. Aliases count, the link gets
  the primary address.
- A link is replaced in one transaction, and only after the new account was found. The sync never just removes one: a
  user who is unknown to Google keeps the link they have.
- A match by e-mail only creates links. Replacing needs the attribute.
- Everything ambiguous is refused and reported: one Google account that matches several users, or that is linked to
  another user of the realm already. Other realms do not matter, each has its own links.
- Suspended Google accounts are not linked. Links to deleted or suspended accounts are not removed: nobody can sign in
  with them. [keycloak-user-cleanup](../keycloak-user-cleanup/README.md) removes them once the user is disabled.

## Start with a dry run

1. Save the provider with **Dry run** on, then **Action > Sync all users**. The yellow message shows the numbers, e.g.
   "Dry run, nothing was changed. Would be: 12 added, 0 updated, 1 removed; 14 groups". The names are in the server log.
2. Turn **Dry run** off, save, sync again. A green message shows what was done. A yellow one starting with "Done" means
   there were problems; it names the first ones, the log has all.
3. Turn on **Periodic full sync** and set the period in seconds, e.g. `3600`. "Periodic changed users sync" does the
   same full sync, as Google cannot be asked for changes only; leave it off.

Use both providers with a dry run each, links first.

**Unlink users** and **Remove imported** in the same menu are Keycloak's and do nothing here, as these providers import
no users. Deleting a provider stops its sync and changes no groups or links.

Every change is an **admin event**, like the same change made in the admin console, if the realm saves them (Realm settings >
Events > Admin events settings; "Include representation" for the details): who was added to or removed from which group,
which link was created or replaced and what it replaced. The event's details name the provider as `source`. With
[keycloak-event-notification](../keycloak-event-notification/README.md) they are e-mailed too. A first sync can write tens
of thousands of events: set an expiration, or turn saving off for that run.

Every change is also logged (`Added user 'x' (...) to group /Staff/HR`, `Linked user 'x' (...) to x@example.com`). A sync
started by hand is also an admin event.

## Size

Google lists 200 members per request and allows 2400 requests per minute; when it asks to slow down, the sync waits and
tries again. Measured with a simulated Google (150 ms per request) and Keycloak's development database: 8000 links in
11 s; 40 groups of 1000 people in 52 s the first time, 39 s when nothing had changed, most of it waiting for Google.

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| `unauthorized_client` | The client ID or one of the scopes is missing in the domain-wide delegation. New entries can take a while. |
| `HTTP 403 (Not Authorized to access this resource/api)` | The administrator may not read groups or users, or the address is wrong. |
| `HTTP 403 (... has not been used in project ...)` | Enable the Admin SDK API in the service account's project. |
| `The service account key file cannot be read` | Wrong path, or no permission for the user Keycloak runs as. Check every node. |
| `N people in Google groups have no linked Keycloak user` | They have no link yet: run the link sync, or they have no Keycloak user. |
| `... more than the allowed 20%. Nobody was removed.` | Check the group in Google. If it is right, enter the group under **Approved large removals** and sync again. |
| Nothing happens periodically | The provider is disabled, or its period is not set. |
