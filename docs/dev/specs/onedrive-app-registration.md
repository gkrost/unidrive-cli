# OneDrive: the profile's app registration (`application_id`)

**Status:** implemented (`OneDriveConfig.DEFAULT_APP_ID`, the `application_id` profile setting; the 127.0.0.1 redirect default, #1240, closed 2026-12-09).

The engine signs in to Microsoft Graph with OAuth 2.0 as a **public client** (no client secret) against one
Entra app registration. That registration is this build's own: a public client id compiled in as
`OneDriveConfig.DEFAULT_APP_ID`. A fork or redistributor that ships binaries under its own name registers its
own public client and points profiles at it with the `application_id` profile setting; it never changes this
build's compiled-in default.

## The setting

`profile set <profile> application_id <guid>` (a GUID as Entra issues them; the same validation runs again
wherever the engine reads the profile, so a hand-edited config.toml is refused with the key named too).
Unset means the build's own registration — existing profiles need nothing.

The selected id reaches every request that names a client:

| Path | Where the id goes |
|---|---|
| Browser sign-in (PKCE + loopback redirect) | `client_id` of the `/authorize` URL and of the code-exchange POST |
| Device-code sign-in | `client_id` of the `/devicecode` POST and of every token poll |
| Refresh | `client_id` of the `/token` refresh POST |
| Tenant admin consent (work/school) | `client_id` of the `adminconsent` URL |

A device-code flow survives the process that began it (`device-flow.json` in the profile folder). The file
carries the registration the flow began at, next to the authority it began at: the device code was issued to
that client, so a later `auth complete` polls the same registration even when the profile's `application_id`
has changed since.

## Changing the registration of an authenticated profile

The stored refresh token belongs to the registration it was issued to. After `application_id` changes, the
next refresh presents it to the new registration and Microsoft refuses it (`invalid_client` / `invalid_grant`),
which surfaces as an authentication failure of the profile. The user signs in again (`unidrive auth`, or the
front-end's sign-in), which requests consent for the new registration. Nothing else migrates: the token file
is simply replaced at the next sign-in, and `AccountOwner` still pins the profile to one account across
registrations.

## Registering a public client (forks and redistributors)

In the Microsoft Entra admin center:

1. **New registration**, accounts in **one org directory or any org directory** (personal accounts need the
   `consumers` audience; a fork that targets personal accounts picks *personal Microsoft accounts* or the
   combined audience).
2. **Authentication**: add a **Mobile and desktop application** platform with redirect URI
   `http://127.0.0.1:<port>/callback` — the engine's loopback callback listens on `127.0.0.1` and registers the
   same literal (RFC 8252 section 7.3; #1240). Builds can still use `localhost` for one release through the profile key
   `oauth_redirect_host = "localhost"`; a registration that must serve those builds also lists
   `http://localhost:<port>/callback`. Public clients need no client secret.
3. Enable **Allow public client flows**.
4. Copy the **Application (client) ID** GUID into `profile set <profile> application_id <guid>`.

No API permissions need to be added by hand: the sign-in requests its Graph scopes dynamically (delegated);
the registration only has to permit the requested ones, which the default configuration does.

## Checking that sign-in uses your registration

- `profile list --json` prints the profile's `application_id` (null when unset).
- The sign-in URLs carry the id: the `/authorize` URL and the `/devicecode` request body name your GUID, and
  Microsoft's consent screen shows your registration's publisher and name.
- The engine-side tests generate these requests against a fake transport and assert the client id end to end
  (`OneDriveApplicationIdTest`), so a build that drops the setting fails its tests before it ships.
