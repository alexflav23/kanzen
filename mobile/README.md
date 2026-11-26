# Kanzen mobile

The Flutter companion is a **partial, API-backed sandbox client**, not a generated
starter shell and not a production mobile release. It contains six screens, a
hand-written API/session layer, role-trimmed navigation, and working sandbox
approve/reject/confirm actions.

Verified locally on 2026-08-12:

```sh
flutter analyze
flutter test
```

Analysis was clean and 17 tests passed. These are dated local results; the required
GitHub CI matrix is tracked in
[#8](https://github.com/alexflav23/kanzen/issues/8).

Major missing work includes hosted Cognito sign-in, native camera/OCR upload,
offline queueing, APNs/FCM delivery, deep links, device/signing validation, and
store release. See [#23](https://github.com/alexflav23/kanzen/issues/23) and the
cross-cutting integration issues linked from
[`../specs/00-implementation-checkpoint.md`](../specs/00-implementation-checkpoint.md).

For the target contract, see
[`../specs/F31-flutter-companion.md`](../specs/F31-flutter-companion.md).
