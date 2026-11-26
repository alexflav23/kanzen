# Kanzen Mobile Architecture (Wave 2 — Issues #11 & #23)

## 1. Authentication Lifecycle (`lib/auth/cognito_pkce_auth.dart`, `lib/state/session.dart`)
- **AWS Cognito Hosted UI OAuth2 + PKCE (`S256`)**:
  - `CognitoPkceAuth` generates 256-bit cryptographically random `code_verifier` tokens, computes unpadded RFC 7636 `S256` `code_challenge` digests, validates CSRF `state` parameters, exchanges authorization codes via `POST /oauth2/token`, and supports Cognito refresh-token rotation.
  - `JwtInspector` inspects `exp` claims prior to authenticated requests (`ApiClient.beforeRequestTokenProvider`) so expiring tokens are refreshed single-flight before hitting `/api/*`.
  - **Session Revocation & Policy Wipe**: `401` responses (when refresh fails or is unavailable), `AuthRevokedException` (`invalid_grant`), and voluntary `signOut()` wipe tokens, `KeyStore` secrets, push registrations, and all encrypted offline queue files on disk.
  - **Kanzen Signature Sign-In UI (`lib/screens/login.dart`)**: Styled in the signature obsidian & champagne-gold palette (`#08080A` / `#131210` / `#DFB96B` / `#F6F1E7`), presenting Cognito Hosted UI sign-in as primary and Demo Mode personas clearly separated for local sandbox development.

## 2. Capture & Durable Encrypted Offline Queue (`lib/capture/`, `lib/security/`)
- **`MediaCaptureSource`**: Injectable camera & file-picker interface backed by `MethodChannel('com.kanzen.mobile/capture')` in production and `FakeMediaCaptureSource` in headless tests.
- **`CaptureScreen`**: Reachable from the app shell (`DashboardScreen`), `TriageScreen` FAB, `InventoryScreen`, and `kanzen://capture` deep links; supports **Receipts**, **Documents**, and **Asset / Vehicle Photos** with preview and polymorphic target entity links.
- **`EncryptedUploadQueue` + `EnvelopeCipher` + `KeyStore`**:
  - Encrypts both metadata (`<opaque>.meta.kenc`) and raw media bytes (`<opaque>.blob.kenc`) at rest using pure-Dart **AES-256-GCM** (`KZ01` envelope + 96-bit random nonce + 128-bit authentication tag + per-entry AAD) keyed by `KeyStore` (`com.kanzen.mobile/keystore`).
  - Survives process termination and offline periods; computes deterministic `sha256` + `idempotencyKey` (`Idempotency-Key` & `X-Content-Sha256` headers + encrypted completed ledger) so retries never create duplicate documents or receipts.
  - Implements bounded exponential backoff (`pending | uploading | retry_scheduled | failed_permanent`) surfaced through `PendingUploadsBanner` and `PendingUploadsSheet` with manual retry and discard controls.

## 3. Push Notifications & Authenticated Deep Links (`lib/notifications/`, `lib/navigation/`)
- **`PushNotificationManager`**: Registers (`POST /api/notifications/devices`), rotates, and revokes (`DELETE /api/notifications/devices/:token`) APNs/FCM push tokens via `com.kanzen.mobile/push`.
- **`DeepLinkRouter`**: Normalizes `kanzen://` and `https://app.kanzen.family/` links (`/inbox`, `/assets/:id`, `/properties/:id`, `/finance`, `/people`, `/tasks`, `/capture`, `/auth/callback`), stashes unauthenticated links across sign-in, enforces RBAC role/permission gates (`No access`), and handles `404` / resolved targets cleanly.
