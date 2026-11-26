# Kanzen mobile (`mobile/`)

> **Status: partial, API-backed sandbox client (`2026-11-26`, `d7b7ad5`).**
> Authoritative status and `F31` scenario traceability live in
> [`../specs/00-implementation-checkpoint.md`](../specs/00-implementation-checkpoint.md)
> and binding mobile decisions (`DEC-002`, `DEC-009`, `DEC-011`, `DEC-113`–`DEC-115`) in
> [`../specs/03-decision-register.md`](../specs/03-decision-register.md).

The Flutter companion contains a handwritten Dart API/session layer (`DEC-115`),
role-trimmed navigation (`Staff` hides Inventory/Money), design-token parity with the
3-mode Kanzen palette (`kanzen` / `light` / `dark`, `DEC-006`), six live API-backed
screens targeting local API `:28080` (alongside web `:23020`, admin `:29990`, Postgres
`:25432`, LocalStack `:24566`), and working Triage confirm/reject + Money approve/reject
writes.

## Local verification

```sh
flutter analyze
flutter test
```

17 widget/unit tests and clean static analysis are verified locally; unified GitHub
Actions CI gating is tracked in [#8](https://github.com/alexflav23/kanzen/issues/8) (`DEC-009`).

## Open roadmap items

- **Authentication (`DEC-002`, `DEC-011`):** Hosted AWS Cognito sign-in (SRP + TOTP MFA + Google/Apple OIDC) alongside isolated local `KANZEN_DEMO_MODE` — [#11](https://github.com/alexflav23/kanzen/issues/11) & [#23](https://github.com/alexflav23/kanzen/issues/23).
- **Capture, offline & push (`DEC-113`, `DEC-114`):** Native camera → S3 upload → Bedrock OCR ([#14](https://github.com/alexflav23/kanzen/issues/14)), durable offline capture outbox, APNs/FCM push delivery ([#15](https://github.com/alexflav23/kanzen/issues/15)), deep links, and iOS/Android signing — [#23](https://github.com/alexflav23/kanzen/issues/23).

Target feature contract: [`../specs/F31-flutter-companion.md`](../specs/F31-flutter-companion.md).
