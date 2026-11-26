import 'dart:convert';
import 'package:http/http.dart' as http;

/// A typed API failure — mirrors the web's `ApiError` (web/src/services/http.ts).
/// `status == 0` means the network/server was unreachable.
class ApiException implements Exception {
  final int status;
  final String code;
  final String detail;
  ApiException(this.status, this.code, this.detail);

  bool get unauthorized => status == 401;
  bool get forbidden => status == 403;
  bool get notFound => status == 404;

  /// True for transient transport or server failures eligible for bounded retry.
  bool get isTransient =>
      status == 0 || status == 408 || status == 429 || status >= 500;

  /// True when the server signals that the session/account/policy was revoked.
  bool get isSessionRevocation =>
      status == 401 ||
      (status == 403 &&
          (code == 'session_revoked' ||
              code == 'token_revoked' ||
              code == 'account_disabled' ||
              code == 'policy_wipe'));

  @override
  String toString() => '$code: $detail';
}

/// The single place the companion talks to the backend. Mirrors the web `api()`
/// wrapper: attaches the bearer token, maps non-2xx to [ApiException] by reading
/// the backend's `{status,code,detail}` shape, and surfaces network failures.
///
/// Supports optional lifecycle hooks used by [Session]:
/// - [beforeRequestTokenProvider] proactively inspects JWT expiry and rotates
///   tokens before sending authenticated requests.
/// - [onAuthFailure] notifies [Session] on 401/session-revocation responses so
///   it can attempt a single refresh or wipe sensitive state and sign out.
class ApiClient {
  final String baseUrl;
  final http.Client? _injectedHttp;
  http.Client? _lazyHttp;

  /// The current bearer token (Cognito ID token in prod, dev-minted JWT in the
  /// sandbox). Mutated by [Session] on sign-in/refresh/out.
  String? token;

  /// Optional proactive token provider invoked prior to authenticated calls.
  Future<String?> Function()? beforeRequestTokenProvider;

  /// Optional recovery/revocation hook invoked when a request fails with 401 or
  /// session revocation. Returns `true` if the token was refreshed and the
  /// request should be retried once.
  Future<bool> Function(ApiException error, String path)? onAuthFailure;

  ApiClient({
    required this.baseUrl,
    http.Client? httpClient,
    this.token,
    this.beforeRequestTokenProvider,
    this.onAuthFailure,
  }) : _injectedHttp = httpClient;

  http.Client get _http => _injectedHttp ?? (_lazyHttp ??= http.Client());

  Future<dynamic> get(String path, {Map<String, String>? headers}) =>
      _send('GET', path, null, extraHeaders: headers);

  Future<dynamic> post(
    String path, [
    Object? body,
    Map<String, String>? headers,
  ]) =>
      _send('POST', path, body, extraHeaders: headers);

  Future<dynamic> patch(
    String path, [
    Object? body,
    Map<String, String>? headers,
  ]) =>
      _send('PATCH', path, body, extraHeaders: headers);

  Future<dynamic> delete(String path, {Map<String, String>? headers}) =>
      _send('DELETE', path, null, extraHeaders: headers);

  Future<dynamic> _send(
    String method,
    String path,
    Object? body, {
    Map<String, String>? extraHeaders,
    bool allowRetryOn401 = true,
  }) async {
    final isPublicAuthPath = path == '/api/dev/token';
    if (!isPublicAuthPath && beforeRequestTokenProvider != null) {
      final refreshed = await beforeRequestTokenProvider!();
      if (refreshed != null && refreshed.isNotEmpty) {
        token = refreshed;
      }
    }

    http.Response res;
    try {
      final req = http.Request(method, Uri.parse('$baseUrl$path'));
      req.headers['Accept'] = 'application/json';
      if (extraHeaders != null) {
        req.headers.addAll(extraHeaders);
      }
      if (token != null && token!.isNotEmpty) {
        req.headers['Authorization'] = 'Bearer $token';
      }
      if (body != null) {
        req.headers['Content-Type'] = 'application/json';
        req.body = jsonEncode(body);
      }
      res = await http.Response.fromStream(await _http.send(req));
    } catch (_) {
      throw ApiException(0, 'network', 'Could not reach the Kanzen API.');
    }

    if (res.statusCode < 200 || res.statusCode >= 300) {
      var code = 'error';
      var detail = res.reasonPhrase ?? 'HTTP ${res.statusCode}';
      try {
        final m = jsonDecode(res.body) as Map<String, dynamic>;
        if (m['code'] is String) code = m['code'] as String;
        if (m['detail'] is String) detail = m['detail'] as String;
      } catch (_) {
        // non-JSON error body — keep the status-line defaults
      }
      final err = ApiException(res.statusCode, code, detail);
      if (!isPublicAuthPath &&
          allowRetryOn401 &&
          (err.unauthorized || err.isSessionRevocation) &&
          onAuthFailure != null) {
        final shouldRetry = await onAuthFailure!(err, path);
        if (shouldRetry) {
          return _send(
            method,
            path,
            body,
            extraHeaders: extraHeaders,
            allowRetryOn401: false,
          );
        }
      }
      throw err;
    }

    if (res.body.isEmpty) return null;
    return jsonDecode(res.body);
  }
}
