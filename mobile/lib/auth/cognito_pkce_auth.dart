import 'dart:convert';
import 'dart:math';
import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;

/// Compile-time Cognito Hosted UI settings (injectable in tests or via
/// `--dart-define=COGNITO_DOMAIN=... --dart-define=COGNITO_CLIENT_ID=...`).
class CognitoConfig {
  final String domain;
  final String clientId;
  final String redirectUri;
  final String logoutRedirectUri;
  final List<String> scopes;

  const CognitoConfig({
    required this.domain,
    required this.clientId,
    this.redirectUri = 'kanzen://auth/callback',
    this.logoutRedirectUri = 'kanzen://auth/logout',
    this.scopes = const <String>['openid', 'email', 'profile'],
  });

  factory CognitoConfig.fromEnvironment() => const CognitoConfig(
        domain: String.fromEnvironment(
          'COGNITO_DOMAIN',
          defaultValue: 'https://auth.kanzen.family',
        ),
        clientId: String.fromEnvironment(
          'COGNITO_CLIENT_ID',
          defaultValue: 'kanzen-mobile-client',
        ),
        redirectUri: String.fromEnvironment(
          'COGNITO_REDIRECT_URI',
          defaultValue: 'kanzen://auth/callback',
        ),
        logoutRedirectUri: String.fromEnvironment(
          'COGNITO_LOGOUT_URI',
          defaultValue: 'kanzen://auth/logout',
        ),
      );

  bool get isConfigured =>
      domain.trim().isNotEmpty && clientId.trim().isNotEmpty;

  String get normalizedDomain =>
      domain.endsWith('/') ? domain.substring(0, domain.length - 1) : domain;
}

class AuthException implements Exception {
  final String code;
  final String message;
  const AuthException(this.code, this.message);

  @override
  String toString() => '$code: $message';
}

/// Thrown when a refresh token is rejected (`invalid_grant`, 400, 401, or 403),
/// signalling that the session must be terminated and sensitive local state wiped.
class AuthRevokedException extends AuthException {
  const AuthRevokedException(super.code, super.message);
}

/// Inspects JWT payloads without external dependencies so the mobile client can
/// proactively refresh tokens before expiry.
class JwtInspector {
  static Map<String, dynamic>? tryDecodeClaims(String token) {
    final parts = token.split('.');
    if (parts.length != 3) return null;
    try {
      final normalized = base64Url.normalize(parts[1]);
      final jsonStr = utf8.decode(base64Url.decode(normalized));
      final decoded = jsonDecode(jsonStr);
      return decoded is Map<String, dynamic> ? decoded : null;
    } catch (_) {
      return null;
    }
  }

  /// Reads the `exp` claim (UTC) if [token] is a 3-part JWT with a numeric `exp`.
  /// Non-JWT opaque/sandbox tokens return `null`.
  static DateTime? tryReadExpiry(String token) {
    final claims = tryDecodeClaims(token);
    if (claims == null) return null;
    final exp = claims['exp'];
    if (exp is num) {
      return DateTime.fromMillisecondsSinceEpoch(
        exp.toInt() * 1000,
        isUtc: true,
      );
    }
    return null;
  }

  static bool isExpiredOrExpiringSoon(
    String token, {
    DateTime? now,
    Duration leeway = const Duration(seconds: 60),
    DateTime? fallbackExpiresAt,
  }) {
    final current = (now ?? DateTime.now()).toUtc();
    final expiry = tryReadExpiry(token) ?? fallbackExpiresAt?.toUtc();
    if (expiry == null) return false;
    return !expiry.isAfter(current.add(leeway));
  }

  /// Helper used in tests and diagnostics to construct an unsigned/HMAC-shaped
  /// JWT with deterministic claims (including `exp`).
  static String buildUnsignedJwt(Map<String, Object?> claims) {
    String b64(Object v) =>
        base64UrlEncode(utf8.encode(jsonEncode(v))).replaceAll('=', '');
    final header = b64(<String, String>{'alg': 'RS256', 'typ': 'JWT'});
    final payload = b64(claims);
    return '$header.$payload.sig';
  }
}

/// OAuth2 PKCE (`S256`) request parameters per RFC 7636.
class PkceChallenge {
  final String codeVerifier;
  final String codeChallenge;
  final String state;
  final DateTime createdAt;

  const PkceChallenge({
    required this.codeVerifier,
    required this.codeChallenge,
    required this.state,
    required this.createdAt,
  });

  String get method => 'S256';
}

/// Token bundle returned by Cognito `/oauth2/token`.
class CognitoTokenSet {
  final String idToken;
  final String accessToken;
  final String? refreshToken;
  final DateTime expiresAt;
  final String tokenType;

  const CognitoTokenSet({
    required this.idToken,
    required this.accessToken,
    required this.refreshToken,
    required this.expiresAt,
    this.tokenType = 'Bearer',
  });

  /// Kanzen's backend validates the Cognito ID token via JWKS (matching web
  /// `cognito.ts`), falling back to `accessToken` only if `idToken` is empty.
  String get bearerToken => idToken.isNotEmpty ? idToken : accessToken;

  bool isExpiringSoon({
    DateTime? now,
    Duration leeway = const Duration(seconds: 60),
  }) =>
      JwtInspector.isExpiredOrExpiringSoon(
        bearerToken,
        now: now,
        leeway: leeway,
        fallbackExpiresAt: expiresAt,
      );

  Map<String, Object?> toJson() => <String, Object?>{
        'idToken': idToken,
        'accessToken': accessToken,
        'refreshToken': refreshToken,
        'expiresAt': expiresAt.toUtc().toIso8601String(),
        'tokenType': tokenType,
      };

  factory CognitoTokenSet.fromJson(Map<String, dynamic> j) => CognitoTokenSet(
        idToken: (j['idToken'] as String?) ?? '',
        accessToken: (j['accessToken'] as String?) ?? '',
        refreshToken: j['refreshToken'] as String?,
        expiresAt: DateTime.parse(j['expiresAt'] as String).toUtc(),
        tokenType: (j['tokenType'] as String?) ?? 'Bearer',
      );
}

/// Abstraction over platform system-browser OAuth sessions
/// (`ASWebAuthenticationSession` on iOS / Custom Tabs on Android).
abstract class AuthBrowserLauncher {
  Future<Uri?> launchAuthSession({
    required Uri authorizeUri,
    required String callbackScheme,
  });
}

class MethodChannelAuthBrowserLauncher implements AuthBrowserLauncher {
  static const MethodChannel defaultChannel =
      MethodChannel('com.kanzen.mobile/auth');

  final MethodChannel _channel;
  const MethodChannelAuthBrowserLauncher({MethodChannel? channel})
      : _channel = channel ?? defaultChannel;

  @override
  Future<Uri?> launchAuthSession({
    required Uri authorizeUri,
    required String callbackScheme,
  }) async {
    try {
      final result = await _channel.invokeMethod<String>(
        'launchAuthSession',
        <String, Object?>{
          'authorizeUrl': authorizeUri.toString(),
          'callbackScheme': callbackScheme,
        },
      );
      if (result == null || result.isEmpty) return null;
      return Uri.parse(result);
    } on MissingPluginException {
      throw const AuthException(
        'browser_unavailable',
        'Cognito Hosted UI browser session requires an iOS/Android device build '
            'or callback redirect. Use Demo Mode for local sandbox testing.',
      );
    } on PlatformException catch (e) {
      if (e.code == 'CANCELED' || e.code == 'user_cancelled') return null;
      throw AuthException(e.code, e.message ?? 'Hosted sign-in failed.');
    }
  }
}

/// AWS Cognito Hosted UI OAuth2 Authorization Code + PKCE (`S256`) client.
class CognitoPkceAuth {
  final CognitoConfig config;
  final http.Client? _injectedHttp;
  http.Client? _lazyHttp;
  final AuthBrowserLauncher _launcher;
  final Random _random;
  final DateTime Function() _clock;

  PkceChallenge? _pendingChallenge;

  CognitoPkceAuth({
    CognitoConfig? config,
    http.Client? httpClient,
    AuthBrowserLauncher? browserLauncher,
    Random? random,
    DateTime Function()? clock,
  })  : config = config ?? CognitoConfig.fromEnvironment(),
        _injectedHttp = httpClient,
        _launcher = browserLauncher ?? const MethodChannelAuthBrowserLauncher(),
        _random = random ?? Random.secure(),
        _clock = clock ?? DateTime.now;

  http.Client get _http => _injectedHttp ?? (_lazyHttp ??= http.Client());

  PkceChallenge? get pendingChallenge => _pendingChallenge;

  /// Generates a high-entropy URL-safe RFC 7636 PKCE `code_verifier`
  /// (32 random octets → 43 unpadded base64url chars by default).
  String generateCodeVerifier({int byteLength = 32}) {
    if (byteLength < 32 || byteLength > 96) {
      throw ArgumentError.value(
        byteLength,
        'byteLength',
        'RFC 7636 requires 32..96 octets (43..128 base64url chars).',
      );
    }
    final bytes = List<int>.generate(byteLength, (_) => _random.nextInt(256));
    return _base64UrlNoPad(bytes);
  }

  /// Computes `BASE64URL-ENCODE(SHA256(ASCII(codeVerifier)))` without `=` padding.
  static String computeCodeChallengeS256(String codeVerifier) {
    if (codeVerifier.length < 43 || codeVerifier.length > 128) {
      throw ArgumentError.value(
        codeVerifier.length,
        'codeVerifier',
        'RFC 7636 requires code_verifier length between 43 and 128 characters.',
      );
    }
    final digest = sha256.convert(ascii.encode(codeVerifier));
    return _base64UrlNoPad(digest.bytes);
  }

  String generateState({int byteLength = 18}) {
    final bytes = List<int>.generate(byteLength, (_) => _random.nextInt(256));
    return _base64UrlNoPad(bytes);
  }

  /// Creates and stashes a fresh [PkceChallenge] for an authorization round-trip.
  PkceChallenge createPkceChallenge() {
    final verifier = generateCodeVerifier();
    final challenge = PkceChallenge(
      codeVerifier: verifier,
      codeChallenge: computeCodeChallengeS256(verifier),
      state: generateState(),
      createdAt: _clock().toUtc(),
    );
    _pendingChallenge = challenge;
    return challenge;
  }

  /// Builds the Cognito Hosted UI `/oauth2/authorize` URL with `S256` PKCE.
  Uri buildAuthorizeUri(
    PkceChallenge challenge, {
    String? identityProvider,
  }) {
    final base = Uri.parse('${config.normalizedDomain}/oauth2/authorize');
    final params = <String, String>{
      'response_type': 'code',
      'client_id': config.clientId,
      'redirect_uri': config.redirectUri,
      'scope': config.scopes.join(' '),
      'state': challenge.state,
      'code_challenge': challenge.codeChallenge,
      'code_challenge_method': challenge.method,
      if (identityProvider != null && identityProvider.isNotEmpty)
        'identity_provider': identityProvider,
    };
    return base.replace(queryParameters: params);
  }

  /// Builds the Cognito Hosted UI `/logout` URL.
  Uri buildLogoutUri() {
    final base = Uri.parse('${config.normalizedDomain}/logout');
    return base.replace(queryParameters: <String, String>{
      'client_id': config.clientId,
      'logout_uri': config.logoutRedirectUri,
    });
  }

  /// Launches the Cognito Hosted UI, validates the returned callback URI + CSRF
  /// state, and exchanges the authorization code at `/oauth2/token`.
  /// Returns `null` if the user dismissed the sign-in sheet.
  Future<CognitoTokenSet?> authorizeAndExchange({
    String? identityProvider,
  }) async {
    final challenge = createPkceChallenge();
    final authorizeUri =
        buildAuthorizeUri(challenge, identityProvider: identityProvider);
    final callbackScheme = Uri.parse(config.redirectUri).scheme;
    final callbackUri = await _launcher.launchAuthSession(
      authorizeUri: authorizeUri,
      callbackScheme: callbackScheme,
    );
    if (callbackUri == null) {
      _pendingChallenge = null;
      return null;
    }
    return handleCallbackUri(callbackUri);
  }

  /// Completes a stashed [PkceChallenge] when the app receives an OAuth redirect
  /// deep link (`kanzen://auth/callback?code=...&state=...`).
  Future<CognitoTokenSet> handleCallbackUri(Uri callbackUri) async {
    final pending = _pendingChallenge;
    _pendingChallenge = null;

    final err = callbackUri.queryParameters['error'];
    if (err != null && err.isNotEmpty) {
      final desc =
          callbackUri.queryParameters['error_description'] ?? 'Access denied.';
      throw AuthException(err, desc);
    }

    final code = callbackUri.queryParameters['code'];
    final returnedState = callbackUri.queryParameters['state'];
    if (code == null || code.isEmpty) {
      throw const AuthException(
        'missing_code',
        'Authorization callback did not include an authorization code.',
      );
    }
    if (pending == null) {
      throw const AuthException(
        'no_pending_pkce',
        'No active PKCE sign-in session found for callback.',
      );
    }
    if (_clock().toUtc().difference(pending.createdAt) >
        const Duration(minutes: 10)) {
      throw const AuthException(
        'pkce_expired',
        'Sign-in session expired. Please try signing in again.',
      );
    }

    return exchangeCodeForTokens(
      code: code,
      codeVerifier: pending.codeVerifier,
      expectedState: pending.state,
      returnedState: returnedState,
    );
  }

  /// Exchanges an authorization `code` + PKCE `codeVerifier` against Cognito
  /// `POST /oauth2/token` (`application/x-www-form-urlencoded`).
  Future<CognitoTokenSet> exchangeCodeForTokens({
    required String code,
    required String codeVerifier,
    String? expectedState,
    String? returnedState,
  }) async {
    if (expectedState != null && expectedState != returnedState) {
      throw const AuthException(
        'state_mismatch',
        'OAuth state mismatch — possible CSRF or stale callback.',
      );
    }

    final tokenUri = Uri.parse('${config.normalizedDomain}/oauth2/token');
    http.Response res;
    try {
      res = await _http.post(
        tokenUri,
        headers: const <String, String>{
          'Content-Type': 'application/x-www-form-urlencoded',
          'Accept': 'application/json',
        },
        body: <String, String>{
          'grant_type': 'authorization_code',
          'client_id': config.clientId,
          'code': code,
          'redirect_uri': config.redirectUri,
          'code_verifier': codeVerifier,
        },
      );
    } catch (_) {
      throw const AuthException(
        'network',
        'Could not reach Cognito token endpoint.',
      );
    }

    if (res.statusCode < 200 || res.statusCode >= 300) {
      final (errCode, errDesc) = _parseOAuthError(res);
      throw AuthException(errCode, errDesc);
    }

    return _decodeTokenResponse(res.body, fallbackRefreshToken: null);
  }

  /// Exchanges [refreshToken] at `POST /oauth2/token`, supporting Cognito
  /// refresh-token rotation (adopting a new `refresh_token` when returned, or
  /// preserving [refreshToken] when omitted).
  ///
  /// Throws [AuthRevokedException] on `invalid_grant`, `400`, `401`, or `403`.
  Future<CognitoTokenSet> refreshTokens(String refreshToken) async {
    if (refreshToken.isEmpty) {
      throw const AuthRevokedException(
        'missing_refresh_token',
        'No refresh token available.',
      );
    }

    final tokenUri = Uri.parse('${config.normalizedDomain}/oauth2/token');
    http.Response res;
    try {
      res = await _http.post(
        tokenUri,
        headers: const <String, String>{
          'Content-Type': 'application/x-www-form-urlencoded',
          'Accept': 'application/json',
        },
        body: <String, String>{
          'grant_type': 'refresh_token',
          'client_id': config.clientId,
          'refresh_token': refreshToken,
        },
      );
    } catch (_) {
      throw const AuthException(
        'network',
        'Could not reach Cognito to refresh session.',
      );
    }

    if (res.statusCode == 400 ||
        res.statusCode == 401 ||
        res.statusCode == 403) {
      final (errCode, errDesc) = _parseOAuthError(res);
      throw AuthRevokedException(errCode, errDesc);
    }
    if (res.statusCode < 200 || res.statusCode >= 300) {
      final (errCode, errDesc) = _parseOAuthError(res);
      throw AuthException(errCode, errDesc);
    }

    return _decodeTokenResponse(res.body, fallbackRefreshToken: refreshToken);
  }

  CognitoTokenSet _decodeTokenResponse(
    String rawBody, {
    required String? fallbackRefreshToken,
  }) {
    final Map<String, dynamic> body;
    try {
      body = jsonDecode(rawBody) as Map<String, dynamic>;
    } catch (_) {
      throw const AuthException(
        'invalid_token_response',
        'Cognito returned an unreadable token payload.',
      );
    }

    final idToken = (body['id_token'] as String?) ?? '';
    final accessToken = (body['access_token'] as String?) ?? '';
    if (idToken.isEmpty && accessToken.isEmpty) {
      throw const AuthException(
        'missing_tokens',
        'Cognito response contained neither id_token nor access_token.',
      );
    }
    final rotatedRefresh = body['refresh_token'] as String?;
    final refreshToken = (rotatedRefresh != null && rotatedRefresh.isNotEmpty)
        ? rotatedRefresh
        : fallbackRefreshToken;

    final expiresIn = (body['expires_in'] as num?)?.toInt() ?? 3600;
    final bearer = idToken.isNotEmpty ? idToken : accessToken;
    final jwtExp = JwtInspector.tryReadExpiry(bearer);
    final computedExp = _clock().toUtc().add(Duration(seconds: expiresIn));
    final expiresAt = jwtExp ?? computedExp;

    return CognitoTokenSet(
      idToken: idToken,
      accessToken: accessToken,
      refreshToken: refreshToken,
      expiresAt: expiresAt,
      tokenType: (body['token_type'] as String?) ?? 'Bearer',
    );
  }

  (String, String) _parseOAuthError(http.Response res) {
    try {
      final m = jsonDecode(res.body) as Map<String, dynamic>;
      final code = (m['error'] as String?) ??
          (m['code'] as String?) ??
          'oauth_error_${res.statusCode}';
      final desc = (m['error_description'] as String?) ??
          (m['detail'] as String?) ??
          'HTTP ${res.statusCode}';
      return (code, desc);
    } catch (_) {
      return ('oauth_error_${res.statusCode}', 'HTTP ${res.statusCode}');
    }
  }

  static String _base64UrlNoPad(List<int> bytes) =>
      base64UrlEncode(bytes).replaceAll('=', '');
}
