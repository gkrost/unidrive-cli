# OneDrive: the least Graph scopes per account type and feature

The engine signs in to Microsoft Graph as a delegated public client. This spec records the permission matrix
behind what the sign-in requests (`OneDriveConfig.requestedGraphScopes()`), the grant lifecycle around it, and
the rows that still need verification against a live account. Microsoft's pages are quoted, not paraphrased;
anything not on this page as a quotation is either code (`file:line`) or marked as not documented.

## Requested scopes

| Profile | Sign-in asks | Why |
|---|---|---|
| default (any account type) | `Files.ReadWrite` | the own-drive read/write scope covers every default-profile operation |
| `include_shared = true` | `Files.ReadWrite` + `Files.ReadWrite.All` | transitional: the retired listing refuses narrower tokens, see below |
| webhook on a personal authority | `Files.ReadWrite` | a personal webhook subscription needs `Files.Read` at least |
| webhook on a work/school authority (`organizations`, a tenant, `common`, an unparsable authority) | `Files.ReadWrite` + `Files.Read.All` | what the subscription API names there |

The OIDC scopes (`openid offline_access`) wrap the Graph ones in every authorize and device-code request
(`OAuthService.scopes`); the refresh grant names no scopes and inherits the grant's.

## The matrix, per operation

| Operation | Default profile? | Personal (consumers) | Work or school | Source |
|---|---|---|---|---|
| delta, listChildren, metadata, downloads, uploads, share links, trash, rename/move/delete (all in the own drive) | yes | `Files.ReadWrite` | `Files.ReadWrite` | "Allows the app to read, create, update, and delete the signed-in user's files." — [OneDrive permissions reference](https://learn.microsoft.com/en-us/onedrive/developer/rest-api/concepts/permissions_reference) |
| account lookups at sign-in (`GET /me/drive`, owner id and name) | yes | `Files.ReadWrite` | `Files.ReadWrite` | own-drive read; the provider reads the owner from `/me/drive`, not `/me` (see `core/providers/onedrive/README.md`) |
| socket.io change channel, `GET /me/drive/root/subscriptions/socketIo` | yes (`remote_notifications` default on) | least privileged `Files.Read`; `Files.ReadWrite` is listed among the higher-privileged alternatives | same | [Get websocket endpoint](https://learn.microsoft.com/en-us/graph/api/subscriptions-socketio?view=graph-rest-1.0), Permissions table |
| webhook subscription, `POST /subscriptions` with resource `/me/drive/root` | no (webhook off by default) | driveItem subscriptions: delegated personal "Files.Read" | driveItem subscriptions (OneDrive for Business): delegated "Files.Read.All" | [Create subscription](https://learn.microsoft.com/en-us/graph/api/subscription-post-subscriptions?view=graph-rest-1.0), Permissions table |
| `GET /me/drive/sharedWithMe` (the retired listing behind `include_shared`) | no | "You can't access shared items returned from this API if the request doesn't contain one of the `*.All` permissions." | same | [drive: sharedWithMe](https://learn.microsoft.com/en-us/graph/api/drive-sharedwithme?view=graph-rest-1.0) |

Microsoft's own remarks on the Files permissions
([OneDrive permissions reference](https://learn.microsoft.com/en-us/onedrive/developer/rest-api/concepts/permissions_reference), Remarks):

> The Files.Read, Files.ReadWrite, Files.Read.All, and Files.ReadWrite.All delegated permissions are valid on
> both personal Microsoft accounts and work or school accounts. Note that for personal accounts, Files.Read and
> Files.ReadWrite also grant access to files shared with the signed-in user.

And on subscriptions ([Create subscription](https://learn.microsoft.com/en-us/graph/api/subscription-post-subscriptions?view=graph-rest-1.0)):

| Supported resource | Delegated (work or school account) | Delegated (personal Microsoft account) |
|---|---|---|
| driveItem (user's personal OneDrive) | Not supported | Files.Read |
| driveItem (OneDrive for Business) | Files.Read.All | Not supported |

> To create a subscription, your app must have read permissions for the resource.

The permission matrix does not depend on `sharedWithMe`: the endpoint is retired ("will stop returning data"
after November 2026, per [its page](https://learn.microsoft.com/en-us/graph/api/drive-sharedwithme?view=graph-rest-1.0)),
the successor direction is shortcuts in My files (#1247, owner decision), and the engine's guard already treats
an unusable listing as unknown — held rows, never deletions (#1253, #1255). While the retired call is still in
the code, an `include_shared` profile asks the wider form at sign-in so the listing has the token it demands;
when the successor work removes the call, that column of the matrix goes with it.

## Grant lifecycle

- **Requested vs granted.** What this build asks is `requestedGraphScopes()`; what the account actually granted
  is in the token response's `scope` field, kept as `Token.scope`. The two are independent: a grant can be
  wider (an earlier sign-in asked `Files.ReadWrite.All`) and stays wide until the user revokes it.
- **Narrowing asks nothing away.** OAuth consent never revokes: a build that asks less gets tokens under the
  still-standing grant. An upgrade from an earlier build therefore needs no action; the wider permission simply
  remains until the user removes it in their Microsoft account's app permissions.
- **Enabling a feature that needs more.** Turning the webhook on for a work or school profile after a narrow
  sign-in leaves the token without `Files.Read.All`; the subscription creation then fails (the engine logs a
  warning and falls back to polling — `SyncCommand`). The consent path is the next sign-in: it asks the wider
  set, Microsoft shows the incremental consent, and the refreshed grant covers the feature.
- **Revocation.** The user revokes in their Microsoft account (apps that can access your data). After that the
  next refresh fails (`invalid_grant`) and the profile is not authenticated: the user signs in again, which
  re-requests exactly the scopes above.

## Needs provider verification

- The subscription table's exact behavior with a `Files.ReadWrite`-only token on OneDrive for Business
  ("subscriptions don't support write access permissions when only read access permissions are needed" is a
  recommendation sentence; the table names `Files.Read.All`): the engine asks the documented form, and a
  work/school webhook creation with a narrower grant is expected to 403 — verify against a live tenant.
- Whether a real webhook subscription on a personal account is accepted with `Files.ReadWrite` (the table
  names `Files.Read`; `Files.ReadWrite` is a superset of reads on personal accounts per the Remarks).
- The socket.io endpoint on a work/school tenant with `Files.ReadWrite` only (the table lists it as a
  higher-privileged alternative; verify the channel actually connects).
