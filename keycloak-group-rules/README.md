# keycloak-group-rules

Part of [keycloak-extensions](../README.md).

Puts users into groups by rules, e.g. "everybody from LDAP except the contractors", periodically or by hand. Keycloak can
only give the same default groups to every new user.

It adds the provider `group-rules` under **User federation**, only because Keycloak has a form, a button and a schedule there.
It never answers user lookups or sign-ins.

## Rules

One per line:

```
/All-Staff = ldap and not group /Contractors and not group /Partners
/Sales     = attribute department = Sales*
/Sales     = username jdoe
```

- Left of the first `=` is the path of an existing group, right of it conditions joined by `and`. `not` reverses one.
- Several rules for one group are alternatives: whoever matches one of them belongs into the group.

| Condition | True for |
|---|---|
| `everyone` | all enabled users |
| `ldap` / `local` | where the **user** comes from: LDAP (or another user storage) / created in Keycloak. The groups are Keycloak's in any case. |
| `group /Path` | members of the group or one of its subgroups |
| `attribute name = value` | users with that attribute value |
| `email value` | users with that e-mail |
| `username value` | that user |

In values `*` stands for any text, and case does not matter: `email *@example.com`, `attribute department = *` (has any).
A rule needs at least one condition without `not`, and must not ask for the group it fills. Disabled users and service
accounts are never added.

## Settings

**User federation > Add Group-rules providers**

| Setting | Meaning |
|---|---|
| Rules | See above. Misspelled conditions and unknown groups are refused when saving. |
| Remove others | Off by default: rules only add. On: enabled members of a rule's group who match none of its rules are removed, also those added by hand. |
| Largest removal, % | Safeguard, default 20: if a run would remove more than this share of a group and more than 5 users, it removes nobody from it and reports the group. |
| Dry run | On by default: only reports. |

## Use

1. Save with **Dry run** on, then **Action > Sync all users**. The yellow message shows the numbers, the server log the names.
2. Turn **Dry run** off, save, sync again.
3. Turn on **Periodic full sync**, e.g. `900` seconds. Leave "Periodic changed users sync" off, it does the same.

Every change is logged and, if the realm saves them, an admin event with `group-rules` as its `source`.

## Good to know

- If a group named in a rule is deleted, its rules are not applied and the run reports it.
- A rule that asks for a group filled by another rule sees that group's members as of the start of the run; the next run
  catches up.
- Attributes are those stored in Keycloak. LDAP attributes need a mapper and are as recent as the last LDAP sync.
- Groups that only exist through an LDAP group mapper in read-only mode are not stored in Keycloak and look empty.
- Do not let two syncs fill the same group with "Remove others" on.
