# Nightly provider live tests (#189)

`nightly.yml` runs the OneDrive and Internxt live tests once a day (03:17 UTC) and on manual dispatch, never on
`pull_request`. The jobs are advisory: nothing requires them, and a red run is the notification. Dropbox is not wired
until `DropboxLiveIntegrationTest` is validated.

The repository owner creates the secrets (Settings, Secrets and variables, Actions). No agent handles their values.

| Secret | Used by | Content |
|---|---|---|
| `UNIDRIVE_LIVE_ONEDRIVE_REFRESH_TOKEN` | `live-onedrive` | Refresh token of a dedicated personal OneDrive test account, for the app id in `OneDriveConfig.DEFAULT_APP_ID` (its `token.json` field `refreshToken`) |
| `UNIDRIVE_LIVE_ONEDRIVE_CLIENT_ID` | `live-onedrive` | Optional; only when the token was issued to another app id |
| `UNIDRIVE_LIVE_INTERNXT_CREDENTIALS_JSON` | `live-internxt` | The whole `credentials.json` of the `internxt_test` profile (use a dedicated test account, not the primary one) |

A job whose secret is absent skips with a notice (and a job-summary line); it does not fail.

## How the tests take their credentials

- OneDrive: `LiveGraphIntegrationTest` reads a short-lived access token from `UNIDRIVE_TEST_ACCESS_TOKEN`. The job
  exchanges the refresh secret for one (`scripts/ci/mint-onedrive-access-token.sh`, masked, never printed).
- Internxt: `InternxtSmokeLiveTest` reads `~/.config/unidrive/internxt_test/credentials.json` and needs
  `UNIDRIVE_INTEGRATION_TESTS=true`. The job writes the secret there.
- Both jobs then run `scripts/ci/require-live-tests-ran.sh`, which fails when every test of the class skipped: a green
  run is never a silent skip.

## Re-seeding the OneDrive token (owner decision 2026-11-21, B)

There is no write-back of a rotated token (a workflow cannot rewrite its own secret without a secret-writing PAT). When
the refresh token lapses the job fails with the error annotation "Re-seed the OneDrive token" (`invalid_grant`). Then:
sign in the test account with `unidrive` locally, copy `refreshToken` from its `token.json`, and replace the
`UNIDRIVE_LIVE_ONEDRIVE_REFRESH_TOKEN` secret. Internxt logs no rotation; if its JWT in the secret lapses, replace the
secret with a fresh `credentials.json` the same way.
