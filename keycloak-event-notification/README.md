# keycloak-event-notification

Part of [keycloak-extensions](../README.md).

E-mails administrators what was changed in a realm, by whom and from where. Keycloak can save admin events, but tells
nobody about them.

- **Readable**: names of users, groups, clients and roles instead of IDs; one e-mail for a batch of changes with an
  overview on top.
- **Urgent changes do not wait**: sign-in flows, identity providers, clients, realm settings, or somebody getting a role
  such as `realm-admin`.
- **Nothing is lost**: the extension reads the events Keycloak has saved and remembers how far it got. After a restart or
  an outage of the mail server it continues where it stopped.
- **No secrets**: passwords, secrets, tokens and keys in the changed data are masked.
- Selected **user events**, e.g. `LOGIN_ERROR`, can be included.
- One node of a cluster does the work. Settings are per realm.

## Set up

1. The settings are a tab of the admin console, which needs the feature `declarative-ui`: add it to `features` in
   `keycloak.conf`, run `kc.sh build`, restart. Without the feature nothing is sent.
2. **Realm settings > Email**: the realm's mail server.
3. **Realm settings > Events > Admin events settings**: turn on **Save events** and **Include representation**, and set an
   expiration. Without the representation the e-mails do not say which role was granted, and urgent roles are not
   recognized.
4. **Realm settings > Event notifications** (the last tab, use the arrow on the right): enter the recipients, turn on
   **Send a test e-mail now**, save.

| Setting | Meaning |
|---|---|
| Enabled | Off: nothing is sent. When turned on again, it starts with the events from then on. |
| Recipients | Addresses, one per line. |
| Collect for (minutes) | Default 5, up to 1440. The first change starts the time; everything until then goes into one e-mail. |
| Urgent changes | Resource types that do not wait. Default: `REALM`, `IDENTITY_PROVIDER`, `AUTH_FLOW`, `AUTH_EXECUTION`, `AUTHENTICATOR_CONFIG`, `COMPONENT`, `CLIENT`. |
| Urgent roles | Granting one of these names does not wait. Default: Keycloak's administrative roles. |
| Changes to leave out | Resource types that are never sent. |
| Actors to leave out | Usernames, client IDs, or providers of these extensions such as `google-group-sync`; e.g. the service account of a script. This also leaves out their urgent changes, so choose with care. |
| User events | Types to include. The realm has to save them (Realm settings > Events > User events settings). |
| Show changed data | Include the saved representation, masked and cut to 1500 characters. |
| Time zone | E.g. `Europe/Berlin`. Empty: the server's. |

Settings that cannot work are refused when saving, e.g. if the realm does not save admin events.

## What to expect

- The extension looks every minute, so an urgent e-mail arrives within about two minutes.
- An e-mail shows up to 200 events, urgent ones first, and says how many more there are.
- If the mail server refuses, the same events are tried again every minute. If it accepts at least one recipient, the
  others are only logged, so that one wrong address does not repeat the e-mail for everybody.
- Events are deleted by Keycloak when they expire: keep them longer than a mail server outage may last.
- An outage right after sending can repeat an e-mail, never skip one.
- Somebody who can change the realm can also turn the notifications off. Turning them off is itself a saved admin event,
  but not e-mailed. For an independent trail send Keycloak's log to a SIEM: `spi-events-listener--jboss-logging--include-representation`
  and `--success-level=info` write all events to it.

E-mails use the realm's e-mail theme and default language; English and Ukrainian texts are included, realm localization
can override them (keys `eventNotification...`).

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| No tab "Event notifications" | The feature `declarative-ui` is off, or the tab is hidden behind the arrow at the end of the tabs. |
| `The realm does not save admin events` | Step 3. |
| `the test e-mail to ... failed` | The reason is the mail server's answer. Check Realm settings > Email. |
| No e-mails | Look for `event` in the server log: `E-mailed N events of realm ...` or `could not be e-mailed`. |
| Too many e-mails | Collect longer, leave out the service accounts of scripts, or shorten the urgent lists. |
