import 'dart:async';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../api/kanzen_api.dart';
import '../security/key_store.dart';

/// Platform abstraction over APNs / FCM token provisioning and push-tap events.
abstract class PushTokenProvider {
  String get platform;
  Future<bool> requestPermission();
  Future<String?> getToken();
  Stream<String> get onTokenRefresh;
  Stream<Uri> get onNotificationTap;
  void dispose();
}

/// Production APNs / FCM bridge over `MethodChannel('com.kanzen.mobile/push')`.
class MethodChannelPushTokenProvider implements PushTokenProvider {
  static const MethodChannel defaultChannel =
      MethodChannel('com.kanzen.mobile/push');

  final MethodChannel _channel;
  @override
  final String platform;

  final StreamController<String> _refreshController =
      StreamController<String>.broadcast();
  final StreamController<Uri> _tapController =
      StreamController<Uri>.broadcast();

  MethodChannelPushTokenProvider({
    MethodChannel? channel,
    String? platform,
  })  : _channel = channel ?? defaultChannel,
        platform = platform ??
            (defaultTargetPlatform == TargetPlatform.android ? 'fcm' : 'apns') {
    _channel.setMethodCallHandler(_handleNativeCallback);
  }

  Future<Object?> _handleNativeCallback(MethodCall call) async {
    switch (call.method) {
      case 'onTokenRefresh':
        final tok = call.arguments is Map
            ? (call.arguments as Map)['token'] as String?
            : call.arguments as String?;
        if (tok != null && tok.isNotEmpty) {
          _refreshController.add(tok);
        }
        break;
      case 'onNotificationTap':
        final raw = call.arguments is Map
            ? (call.arguments as Map)['deepLink'] as String?
            : call.arguments as String?;
        if (raw != null && raw.isNotEmpty) {
          final parsed = Uri.tryParse(raw);
          if (parsed != null) _tapController.add(parsed);
        }
        break;
    }
    return null;
  }

  @override
  Future<bool> requestPermission() async {
    try {
      final granted = await _channel.invokeMethod<bool>('requestPermission');
      return granted ?? false;
    } on MissingPluginException {
      return false;
    } on PlatformException {
      return false;
    }
  }

  @override
  Future<String?> getToken() async {
    try {
      return await _channel.invokeMethod<String>('getToken');
    } on MissingPluginException {
      return null;
    } on PlatformException {
      return null;
    }
  }

  @override
  Stream<String> get onTokenRefresh => _refreshController.stream;

  @override
  Stream<Uri> get onNotificationTap => _tapController.stream;

  @override
  void dispose() {
    _refreshController.close();
    _tapController.close();
  }
}

/// Deterministic test double for push token registration, rotation, revocation,
/// and notification-tap deep linking.
class FakePushTokenProvider implements PushTokenProvider {
  @override
  final String platform;
  bool permissionGranted;
  String? currentDeviceToken;

  final StreamController<String> _refreshController =
      StreamController<String>.broadcast();
  final StreamController<Uri> _tapController =
      StreamController<Uri>.broadcast();

  FakePushTokenProvider({
    this.platform = 'apns',
    this.permissionGranted = true,
    this.currentDeviceToken,
  });

  @override
  Future<bool> requestPermission() async => permissionGranted;

  @override
  Future<String?> getToken() async =>
      permissionGranted ? currentDeviceToken : null;

  @override
  Stream<String> get onTokenRefresh => _refreshController.stream;

  @override
  Stream<Uri> get onNotificationTap => _tapController.stream;

  void emitTokenRefresh(String newToken) {
    currentDeviceToken = newToken;
    _refreshController.add(newToken);
  }

  void emitNotificationTap(Uri deepLink) {
    _tapController.add(deepLink);
  }

  @override
  void dispose() {
    _refreshController.close();
    _tapController.close();
  }
}

/// Manages APNs/FCM push device token registration, rotation, and revocation
/// (`POST /api/notifications/devices` & `DELETE /api/notifications/devices/:token`,
/// Issue #23 AC5).
class PushNotificationManager extends ChangeNotifier {
  static const String _storedTokenKey = 'kanzen.push.registered_token';

  final PushTokenProvider provider;
  final KeyStore keyStore;
  final KanzenApi Function() _apiProvider;
  final bool Function() _isAuthenticated;
  final Future<void> Function(Uri uri)? onDeepLinkTap;

  String? _registeredToken;
  String? lastError;
  StreamSubscription<String>? _refreshSub;
  StreamSubscription<Uri>? _tapSub;

  PushNotificationManager({
    required this.provider,
    required this.keyStore,
    required KanzenApi Function() apiProvider,
    required bool Function() isAuthenticated,
    this.onDeepLinkTap,
  })  : _apiProvider = apiProvider,
        _isAuthenticated = isAuthenticated {
    _refreshSub = provider.onTokenRefresh.listen((newToken) {
      if (_isAuthenticated()) {
        rotateToken(newToken);
      }
    });
    _tapSub = provider.onNotificationTap.listen((uri) {
      onDeepLinkTap?.call(uri);
    });
  }

  String? get registeredToken => _registeredToken;
  bool get isRegistered =>
      _registeredToken != null && _registeredToken!.isNotEmpty;

  /// Requests push permission if needed and registers the current device token
  /// with `POST /api/notifications/devices`.
  Future<bool> registerCurrentDevice({
    String? tokenOverride,
    String? platformOverride,
  }) async {
    if (!_isAuthenticated()) return false;
    final String? token;
    if (tokenOverride != null) {
      token = tokenOverride;
    } else {
      final permitted = await provider.requestPermission();
      if (!permitted) return false;
      token = await provider.getToken();
    }
    if (token == null || token.isEmpty) return false;

    final previous =
        _registeredToken ?? await keyStore.readSecret(_storedTokenKey);
    if (previous == token && _registeredToken == token) {
      return true;
    }

    try {
      await _apiProvider().registerPushDevice(
        platform: platformOverride ?? provider.platform,
        token: token,
        previousToken:
            (previous != null && previous != token) ? previous : null,
      );
      if (previous != null && previous.isNotEmpty && previous != token) {
        try {
          await _apiProvider().revokePushDevice(previous);
        } catch (_) {
          // Best-effort cleanup of superseded token.
        }
      }
      _registeredToken = token;
      lastError = null;
      await keyStore.writeSecret(_storedTokenKey, token);
      notifyListeners();
      return true;
    } catch (e) {
      lastError = e.toString();
      notifyListeners();
      return false;
    }
  }

  /// Rotates an active device push token: registers [newToken] and revokes the
  /// superseded token (`DELETE /api/notifications/devices/:oldToken`).
  Future<bool> rotateToken(
    String newToken, {
    String? platformOverride,
  }) async {
    if (newToken.isEmpty || !_isAuthenticated()) return false;
    final oldToken =
        _registeredToken ?? await keyStore.readSecret(_storedTokenKey);
    if (oldToken == newToken) return true;

    try {
      await _apiProvider().registerPushDevice(
        platform: platformOverride ?? provider.platform,
        token: newToken,
        previousToken: oldToken,
      );
      if (oldToken != null && oldToken.isNotEmpty) {
        await _apiProvider().revokePushDevice(oldToken);
      }
      _registeredToken = newToken;
      lastError = null;
      await keyStore.writeSecret(_storedTokenKey, newToken);
      notifyListeners();
      return true;
    } catch (e) {
      lastError = e.toString();
      notifyListeners();
      return false;
    }
  }

  /// Revokes the device's push token on sign-out or session termination
  /// (`DELETE /api/notifications/devices/:token`) and clears local state.
  Future<void> revokeCurrentDevice({bool bestEffort = true}) async {
    final token =
        _registeredToken ?? await keyStore.readSecret(_storedTokenKey);
    _registeredToken = null;
    await keyStore.deleteSecret(_storedTokenKey);
    notifyListeners();

    if (token == null || token.isEmpty) return;
    try {
      await _apiProvider().revokePushDevice(token);
    } catch (_) {
      if (!bestEffort) rethrow;
    }
  }

  /// Local-only clear when the session token was already invalidated (401).
  Future<void> clearLocalState() async {
    _registeredToken = null;
    lastError = null;
    await keyStore.deleteSecret(_storedTokenKey);
    notifyListeners();
  }

  @override
  void dispose() {
    _refreshSub?.cancel();
    _tapSub?.cancel();
    super.dispose();
  }
}
