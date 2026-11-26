import 'api_client.dart';
import 'models.dart';

/// The typed service layer — one method per endpoint the companion consumes,
/// the Dart analogue of the per-domain files in web/src/services/*. Hand-written
/// (no generated client), decoding through the [models]. Authz is enforced by
/// the backend; out-of-scope reads surface as [ApiException] (403/404).
class KanzenApi {
  final ApiClient _c;
  KanzenApi(this._c);

  // ---- auth -----------------------------------------------------------------

  /// DEV sign-in: ask the backend to mint a local JWT for a persona
  /// (POST /api/dev/token). Used explicitly by Demo Mode in local sandboxes.
  Future<String> devToken(String email, String role) async {
    final j = await _c.post('/api/dev/token', {'email': email, 'role': role});
    return (j as Map<String, dynamic>)['token'] as String;
  }

  Future<Me> getMe() async =>
      Me.fromJson(await _c.get('/api/me') as Map<String, dynamic>);

  // ---- reads ----------------------------------------------------------------

  Future<Summary> dashboard() async =>
      Summary.fromJson(await _c.get('/api/dashboard') as Map<String, dynamic>);

  Future<List<Property>> properties() async =>
      ((await _c.get('/api/properties')) as List)
          .map((j) => Property.fromJson(j as Map<String, dynamic>))
          .toList();

  Future<Property> property(String id) async {
    final j = await _c.get('/api/properties/$id') as Map<String, dynamic>;
    final inner = j['property'] is Map<String, dynamic>
        ? j['property'] as Map<String, dynamic>
        : j;
    return Property.fromJson(inner);
  }

  Future<List<Asset>> assets() async => ((await _c.get('/api/assets')) as List)
      .map((j) => Asset.fromJson(j as Map<String, dynamic>))
      .toList();

  Future<Asset> asset(String id) async {
    final j = await _c.get('/api/assets/$id') as Map<String, dynamic>;
    final inner = j['asset'] is Map<String, dynamic>
        ? j['asset'] as Map<String, dynamic>
        : j;
    return Asset.fromJson(inner);
  }

  Future<List<Person>> people() async => ((await _c.get('/api/people')) as List)
      .map((j) => Person.fromJson(j as Map<String, dynamic>))
      .toList();

  Future<List<Expense>> expenses() async =>
      ((await _c.get('/api/expenses')) as List)
          .map((j) => Expense.fromJson(j as Map<String, dynamic>))
          .toList();

  Future<List<TaskItem>> tasks() async => ((await _c.get('/api/tasks')) as List)
      .map((j) => TaskItem.fromJson(j as Map<String, dynamic>))
      .toList();

  Future<TaskItem> task(String id) async =>
      TaskItem.fromJson(await _c.get('/api/tasks/$id') as Map<String, dynamic>);

  // ---- writes (all server-authz'd + audited) --------------------------------

  /// F17 — approve a submitted expense (Manager+/Principal). Kanzen never moves
  /// money; this records the approval decision only.
  Future<void> approveExpense(String id) =>
      _c.post('/api/expenses/$id/approve');
  Future<void> rejectExpense(String id) => _c.post('/api/expenses/$id/reject');

  /// F26 — the Triage stream: proposed agent actions awaiting review.
  Future<List<AgentAction>> agentActions([String status = 'proposed']) async =>
      ((await _c.get('/api/agent/actions?status=$status')) as List)
          .map((j) => AgentAction.fromJson(j as Map<String, dynamic>))
          .toList();

  /// F27 — confirm/reject an agent proposal. Financial/asset items still require
  /// an explicit individual confirm; nothing auto-commits.
  Future<void> confirmAction(String id) =>
      _c.post('/api/agent/actions/$id/confirm');
  Future<void> rejectAction(String id) =>
      _c.post('/api/agent/actions/$id/reject');

  // ---- capture & evidence store (F05 / F13) ---------------------------------

  /// F05 — upload an immutable document original with deterministic SHA-256 and
  /// client idempotency key so retries never create duplicates.
  Future<DocumentRecord> uploadDocument({
    required String name,
    required String category,
    required String contentType,
    required String contentBase64,
    required String sha256,
    required String idempotencyKey,
    String visibility = 'household',
    String source = 'mobile_capture',
    String? propertyId,
  }) async {
    final res = await _c.post(
      '/api/documents',
      <String, Object?>{
        'name': name,
        'category': category,
        'contentType': contentType,
        'contentBase64': contentBase64,
        'sha256': sha256,
        'idempotencyKey': idempotencyKey,
        'visibility': visibility,
        'source': source,
        if (propertyId != null) 'propertyId': propertyId,
      },
      <String, String>{
        'Idempotency-Key': idempotencyKey,
        'X-Content-Sha256': sha256,
      },
    );
    return DocumentRecord.fromUploadJson(res as Map<String, dynamic>);
  }

  /// F05 — attach an uploaded document to a target entity (`asset`, `property`,
  /// `vehicle`, etc.).
  Future<void> linkDocument({
    required String documentId,
    required String targetType,
    required String targetId,
    String? role,
    String? idempotencyKey,
  }) =>
      _c.post(
        '/api/documents/$documentId/links',
        <String, Object?>{
          'targetType': targetType,
          'targetId': targetId,
          'role': role,
        },
        idempotencyKey == null
            ? null
            : <String, String>{'Idempotency-Key': idempotencyKey},
      );

  /// F13 — create/propose a receipt linked to an immutable source document.
  Future<ReceiptRecord> createReceipt({
    required String documentId,
    required String sha256,
    required String idempotencyKey,
    String kind = 'receipt',
    String? merchant,
    int? totalMinor,
    String? currency,
  }) async {
    final res = await _c.post(
      '/api/receipts',
      <String, Object?>{
        'kind': kind,
        'merchant': merchant,
        'totalMinor': totalMinor,
        'currency': currency,
        'documentId': documentId,
        'sha256': sha256,
        'idempotencyKey': idempotencyKey,
        'lines': const <Object>[],
      },
      <String, String>{
        'Idempotency-Key': idempotencyKey,
        'X-Content-Sha256': sha256,
      },
    );
    return ReceiptRecord.fromJson(res as Map<String, dynamic>);
  }

  // ---- push notifications device lifecycle (F34 / #23 AC5) ------------------

  /// Registers or updates a device push token (`POST /api/notifications/devices`).
  Future<RegisteredDevice> registerPushDevice({
    required String platform,
    required String token,
    String? previousToken,
  }) async {
    final res = await _c.post(
      '/api/notifications/devices',
      <String, Object?>{
        'platform': platform,
        'token': token,
        if (previousToken != null) 'previousToken': previousToken,
      },
    );
    if (res is Map<String, dynamic>) {
      return RegisteredDevice.fromJson(<String, dynamic>{
        'platform': platform,
        'token': token,
        ...res,
      });
    }
    return RegisteredDevice(id: token, platform: platform, token: token);
  }

  /// Revokes a device push token (`DELETE /api/notifications/devices/:token`).
  Future<void> revokePushDevice(String token) =>
      _c.delete('/api/notifications/devices/${Uri.encodeComponent(token)}');
}
