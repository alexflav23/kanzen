import 'dart:convert';
import 'dart:io';
import 'package:flutter/widgets.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../api/api_client.dart';
import '../api/kanzen_api.dart';
import '../api/models.dart';
import '../auth/cognito_pkce_auth.dart';
import '../capture/capture_source.dart';
import '../capture/encrypted_upload_queue.dart';
import '../notifications/push_notification_manager.dart';
import '../security/key_store.dart';

/// The real household personas (mirror the web `PERSONAS` + the V2_21 seed). Used
/// explicitly in Demo Mode for local development; the role flows into the
/// backend's default-deny Authorizer.
class Persona {
  final String name;
  final String email;
  final String role;
  const Persona(this.name, this.email, this.role);
}

const kPersonas = <Persona>[
  Persona('Flavian', 'flavian@kanzen.local', 'principal'),
  Persona('Lorna', 'lorna@kanzen.local', 'manager'),
  Persona('Marcia', 'marcia@kanzen.local', 'staff'),
  Persona('Siti', 'siti@kanzen.local', 'staff'),
];

enum AuthStatus { loading, signedOut, signedIn }

enum AuthMode { none, cognito, demo }

const _tokenKey = 'kanzen.token';
const _tokenSetSecretKey = 'kanzen.auth.cognito_token_set';

/// Holds the mobile session:
/// - Cognito Hosted UI OAuth2 + PKCE (`S256`) tokens with proactive refresh and
///   refresh-token rotation ([CognitoPkceAuth]), plus explicit Demo Mode sign-in.
/// - Resolved [Me] principal from `/api/me` driving RBAC tab/route checks.
/// - Durable [EncryptedUploadQueue], [MediaCaptureSource], and
///   [PushNotificationManager] wired so sign-out or 401/403 revocation wipes all
///   sensitive local state.
class Session extends ChangeNotifier {
  final ApiClient client;
  final KeyStore keyStore;
  final CognitoPkceAuth cognitoAuth;
  final MediaCaptureSource mediaCaptureSource;
  final Duration refreshLeeway;
  final DateTime Function() _clock;

  late final EncryptedUploadQueue uploadQueue;
  late final PushNotificationManager pushManager;

  AuthStatus status = AuthStatus.loading;
  AuthMode authMode = AuthMode.none;
  Me? me;
  String? error;
  bool isAuthenticating = false;

  CognitoTokenSet? _tokenSet;
  Future<String?>? _refreshInFlight;
  Future<void> Function(Uri uri)? onPushDeepLink;

  static bool _isFlutterTestBinding() {
    try {
      return WidgetsBinding.instance.runtimeType
          .toString()
          .contains('TestWidgetsFlutterBinding');
    } catch (_) {
      return false;
    }
  }

  Session(
    this.client, {
    KeyStore? keyStore,
    CognitoPkceAuth? cognitoAuth,
    MediaCaptureSource? mediaCaptureSource,
    EncryptedUploadQueue? uploadQueue,
    Directory? uploadQueueDirectory,
    PushNotificationManager? pushManager,
    PushTokenProvider? pushTokenProvider,
    this.refreshLeeway = const Duration(seconds: 60),
    DateTime Function()? clock,
  })  : keyStore = keyStore ??
            (_isFlutterTestBinding()
                ? InMemoryKeyStore()
                : MethodChannelKeyStore()),
        cognitoAuth = cognitoAuth ?? CognitoPkceAuth(clock: clock),
        mediaCaptureSource = mediaCaptureSource ??
            (_isFlutterTestBinding()
                ? FakeMediaCaptureSource()
                : const MethodChannelMediaCaptureSource()),
        _clock = clock ?? DateTime.now {
    this.uploadQueue = uploadQueue ??
        EncryptedUploadQueue(
          storageDirectory: uploadQueueDirectory,
          keyStore: this.keyStore,
          apiProvider: () => api,
          clock: _clock,
          onPolicyRevoked: (err) async {
            if (err.unauthorized || err.isSessionRevocation) {
              await revokeSession(
                reason: 'Session revoked. Local queue wiped.',
              );
            }
          },
        );

    this.pushManager = pushManager ??
        PushNotificationManager(
          provider: pushTokenProvider ??
              (_isFlutterTestBinding()
                  ? FakePushTokenProvider(permissionGranted: false)
                  : MethodChannelPushTokenProvider()),
          keyStore: this.keyStore,
          apiProvider: () => api,
          isAuthenticated: () => status == AuthStatus.signedIn,
          onDeepLinkTap: (uri) async {
            if (onPushDeepLink != null) {
              await onPushDeepLink!(uri);
            }
          },
        );

    client.beforeRequestTokenProvider = _provideFreshTokenBeforeRequest;
    client.onAuthFailure = _handleAuthFailure;
  }

  KanzenApi get api => KanzenApi(client);
  CognitoTokenSet? get tokenSet => _tokenSet;

  /// Restore a persisted session on launch, proactively refreshing an expiring
  /// Cognito token if a refresh token is available, and resolving `/api/me`.
  /// Rejected or revoked tokens wipe local sensitive state and sign out cleanly.
  Future<void> bootstrap() async {
    await uploadQueue.initialize();
    final prefs = await SharedPreferences.getInstance();

    // 1. Check persisted Cognito token set in KeyStore first.
    final rawSet = await keyStore.readSecret(_tokenSetSecretKey);
    if (rawSet != null && rawSet.isNotEmpty) {
      try {
        var restored = CognitoTokenSet.fromJson(
            jsonDecode(rawSet) as Map<String, dynamic>);
        if (restored.isExpiringSoon(now: _clock(), leeway: refreshLeeway)) {
          if (restored.refreshToken != null &&
              restored.refreshToken!.isNotEmpty) {
            restored = await cognitoAuth.refreshTokens(restored.refreshToken!);
            await _persistCognitoTokenSet(restored, prefs);
          } else {
            await _wipeAllSensitiveLocalState(prefs);
            _set(AuthStatus.signedOut);
            return;
          }
        }
        _tokenSet = restored;
        authMode = AuthMode.cognito;
        client.token = restored.bearerToken;
      } on AuthRevokedException {
        await _wipeAllSensitiveLocalState(prefs);
        _set(AuthStatus.signedOut);
        return;
      } catch (_) {
        await _wipeAllSensitiveLocalState(prefs);
        _set(AuthStatus.signedOut);
        return;
      }
    } else {
      // 2. Fallback to persisted bearer token in SharedPreferences.
      final saved = prefs.getString(_tokenKey);
      if (saved == null || saved.isEmpty) {
        _set(AuthStatus.signedOut);
        return;
      }
      if (JwtInspector.isExpiredOrExpiringSoon(
        saved,
        now: _clock(),
        leeway: refreshLeeway,
      )) {
        await _wipeAllSensitiveLocalState(prefs);
        _set(AuthStatus.signedOut);
        return;
      }
      client.token = saved;
      authMode = AuthMode.demo;
    }

    try {
      me = await api.getMe();
      _set(AuthStatus.signedIn);
      await _onAuthenticatedPostHook();
    } on ApiException {
      await _wipeAllSensitiveLocalState(prefs);
      _set(AuthStatus.signedOut);
    }
  }

  /// Primary production sign-in: launches AWS Cognito Hosted UI with OAuth2
  /// Authorization Code + S256 PKCE, exchanges the code at `/oauth2/token`,
  /// persists tokens, and resolves `/api/me`.
  Future<bool> signInWithCognito({String? identityProvider}) async {
    error = null;
    isAuthenticating = true;
    notifyListeners();
    try {
      final tokens = await cognitoAuth.authorizeAndExchange(
        identityProvider: identityProvider,
      );
      if (tokens == null) {
        // User cancelled the system auth browser.
        isAuthenticating = false;
        notifyListeners();
        return false;
      }
      await applyCognitoTokens(tokens);
      return status == AuthStatus.signedIn;
    } on AuthException catch (e) {
      client.token = null;
      error = e.message;
      isAuthenticating = false;
      _set(AuthStatus.signedOut);
      return false;
    } on ApiException catch (e) {
      await _wipeAllSensitiveLocalState();
      error = e.status == 0 ? e.detail : 'Sign-in failed: ${e.detail}';
      isAuthenticating = false;
      _set(AuthStatus.signedOut);
      return false;
    }
  }

  /// Completes a pending PKCE Hosted UI flow when the app receives an incoming
  /// `kanzen://auth/callback?code=...&state=...` redirect link.
  Future<bool> completeCognitoCallback(Uri callbackUri) async {
    error = null;
    isAuthenticating = true;
    notifyListeners();
    try {
      final tokens = await cognitoAuth.handleCallbackUri(callbackUri);
      await applyCognitoTokens(tokens);
      return status == AuthStatus.signedIn;
    } on AuthException catch (e) {
      error = e.message;
      isAuthenticating = false;
      _set(AuthStatus.signedOut);
      return false;
    } on ApiException catch (e) {
      await _wipeAllSensitiveLocalState();
      error = e.status == 0 ? e.detail : 'Sign-in failed: ${e.detail}';
      isAuthenticating = false;
      _set(AuthStatus.signedOut);
      return false;
    }
  }

  /// Applies an exchanged [CognitoTokenSet] and resolves `/api/me`.
  Future<void> applyCognitoTokens(CognitoTokenSet tokens) async {
    _tokenSet = tokens;
    authMode = AuthMode.cognito;
    client.token = tokens.bearerToken;
    final prefs = await SharedPreferences.getInstance();
    await _persistCognitoTokenSet(tokens, prefs);
    me = await api.getMe();
    isAuthenticating = false;
    _set(AuthStatus.signedIn);
    await _onAuthenticatedPostHook();
  }

  /// Explicit Demo Mode persona sign-in for local sandbox development.
  Future<void> signInDev(Persona persona) async {
    error = null;
    isAuthenticating = true;
    notifyListeners();
    try {
      final token = await api.devToken(persona.email, persona.role);
      _tokenSet = null;
      authMode = AuthMode.demo;
      client.token = token;
      me = await api.getMe();
      final prefs = await SharedPreferences.getInstance();
      await prefs.setString(_tokenKey, token);
      await keyStore.deleteSecret(_tokenSetSecretKey);
      isAuthenticating = false;
      _set(AuthStatus.signedIn);
      await _onAuthenticatedPostHook();
    } on ApiException catch (e) {
      client.token = null;
      isAuthenticating = false;
      error = e.status == 0 ? e.detail : 'Sign-in failed: ${e.detail}';
      _set(AuthStatus.signedOut);
    }
  }

  /// Proactively inspects the current JWT's `exp` claim and rotates tokens via
  /// Cognito `/oauth2/token` when within [refreshLeeway] of expiry.
  Future<String?> ensureFreshToken() => _provideFreshTokenBeforeRequest();

  Future<String?> _provideFreshTokenBeforeRequest() {
    final currentSet = _tokenSet;
    if (currentSet != null) {
      if (!currentSet.isExpiringSoon(now: _clock(), leeway: refreshLeeway)) {
        return Future<String?>.value(currentSet.bearerToken);
      }
      return _refreshInFlight ??= _runSingleFlightRefresh(currentSet);
    }

    final rawToken = client.token;
    if (rawToken != null &&
        rawToken.isNotEmpty &&
        JwtInspector.isExpiredOrExpiringSoon(
          rawToken,
          now: _clock(),
          leeway: Duration.zero,
        )) {
      // Non-refreshable expired JWT: wipe and sign out immediately.
      return _expireWithoutRefresh();
    }
    return Future<String?>.value(rawToken);
  }

  Future<String?> _runSingleFlightRefresh(CognitoTokenSet expiringSet) async {
    try {
      final rt = expiringSet.refreshToken;
      if (rt == null || rt.isEmpty) {
        await revokeSession(reason: 'Session expired. Please sign in again.');
        throw ApiException(401, 'unauthorized', 'Session expired.');
      }
      final rotated = await cognitoAuth.refreshTokens(rt);
      _tokenSet = rotated;
      client.token = rotated.bearerToken;
      final prefs = await SharedPreferences.getInstance();
      await _persistCognitoTokenSet(rotated, prefs);
      notifyListeners();
      return rotated.bearerToken;
    } on AuthRevokedException {
      await revokeSession(reason: 'Session expired. Please sign in again.');
      throw ApiException(401, 'unauthorized', 'Session revoked.');
    } finally {
      _refreshInFlight = null;
    }
  }

  Future<String?> _expireWithoutRefresh() async {
    await revokeSession(reason: 'Session expired. Please sign in again.');
    throw ApiException(401, 'unauthorized', 'Session expired.');
  }

  Future<bool> _handleAuthFailure(ApiException err, String path) async {
    // If we hold a refresh token and receive a 401, try one token rotation
    // before terminating the session.
    final currentSet = _tokenSet;
    if (err.unauthorized &&
        currentSet != null &&
        currentSet.refreshToken != null &&
        currentSet.refreshToken!.isNotEmpty) {
      try {
        await (_refreshInFlight ??= _runSingleFlightRefresh(currentSet));
        return status == AuthStatus.signedIn && client.token != null;
      } catch (_) {
        return false;
      }
    }

    await revokeSession(
      reason: err.unauthorized
          ? 'Session expired or revoked. Please sign in again.'
          : err.detail,
    );
    return false;
  }

  /// Terminates the session upon 401/403 revocation, wiping all encrypted
  /// offline captures, cached tokens, and push state.
  Future<void> revokeSession({String? reason}) async {
    error = reason;
    await pushManager.clearLocalState();
    await _wipeAllSensitiveLocalState();
    _set(AuthStatus.signedOut);
  }

  /// Voluntary sign-out: revokes any registered push device token on the server
  /// while the bearer is still valid, then wipes all encrypted local state.
  Future<void> signOut() async {
    error = null;
    await pushManager.revokeCurrentDevice(bestEffort: true);
    await _wipeAllSensitiveLocalState();
    _set(AuthStatus.signedOut);
  }

  Future<void> _onAuthenticatedPostHook() async {
    await pushManager.registerCurrentDevice();
    if (uploadQueue.hasPending) {
      await uploadQueue.processDue();
    }
  }

  Future<void> _persistCognitoTokenSet(
    CognitoTokenSet tokens,
    SharedPreferences prefs,
  ) async {
    await keyStore.writeSecret(_tokenSetSecretKey, jsonEncode(tokens.toJson()));
    await prefs.setString(_tokenKey, tokens.bearerToken);
  }

  Future<void> _wipeAllSensitiveLocalState(
      [SharedPreferences? existing]) async {
    client.token = null;
    me = null;
    _tokenSet = null;
    authMode = AuthMode.none;
    isAuthenticating = false;
    final prefs = existing ?? await SharedPreferences.getInstance();
    await prefs.remove(_tokenKey);
    await uploadQueue.wipe();
    await pushManager.clearLocalState();
    await keyStore.wipeAll();
  }

  bool can(String resource, [String level = 'read']) =>
      me?.can(resource, level) ?? false;

  void _set(AuthStatus s) {
    status = s;
    notifyListeners();
  }
}

/// Exposes the [Session] to the widget tree (analogue of the web AuthContext).
class SessionScope extends InheritedNotifier<Session> {
  const SessionScope(
      {super.key, required Session session, required super.child})
      : super(notifier: session);

  static Session of(BuildContext context) {
    final scope = context.dependOnInheritedWidgetOfExactType<SessionScope>();
    assert(scope != null, 'No SessionScope found in context');
    return scope!.notifier!;
  }
}
