import 'dart:convert';
import 'dart:math';
import 'package:flutter/services.dart';

/// Injectable secure secret and master-key store.
///
/// In production on iOS/Android, [MethodChannelKeyStore] delegates to platform
/// Keychain (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`) / Android
/// Keystore via `com.kanzen.mobile/keystore`. In unit and widget tests,
/// [InMemoryKeyStore] provides deterministic, isolated key management.
abstract class KeyStore {
  static const String defaultMasterKeyAlias = 'kanzen.offline_queue.master_key';

  /// Reads the 256-bit (32-byte) master key for [alias], creating and persisting
  /// a cryptographically random key on first use.
  Future<Uint8List> readOrCreateMasterKey({
    String alias = defaultMasterKeyAlias,
  });

  /// Destroys the master key for [alias] (cryptographic erasure).
  Future<void> deleteMasterKey({String alias = defaultMasterKeyAlias});

  Future<String?> readSecret(String key);
  Future<void> writeSecret(String key, String value);
  Future<void> deleteSecret(String key);

  /// Clears all secrets and destroys all managed master keys (invoked on
  /// sign-out or 401/403 session revocation).
  Future<void> wipeAll();
}

/// Platform Keychain / Android Keystore implementation over MethodChannel.
/// Gracefully falls back to an ephemeral in-memory map if the host platform
/// has not registered `com.kanzen.mobile/keystore` (e.g. desktop/headless tests).
class MethodChannelKeyStore implements KeyStore {
  static const MethodChannel defaultChannel =
      MethodChannel('com.kanzen.mobile/keystore');

  final MethodChannel _channel;
  final Random _random;
  final Map<String, String> _fallback = <String, String>{};

  MethodChannelKeyStore({MethodChannel? channel, Random? random})
      : _channel = channel ?? defaultChannel,
        _random = random ?? Random.secure();

  @override
  Future<Uint8List> readOrCreateMasterKey({
    String alias = KeyStore.defaultMasterKeyAlias,
  }) async {
    final existing = await readSecret(alias);
    if (existing != null && existing.isNotEmpty) {
      try {
        final decoded = base64Url.decode(base64Url.normalize(existing));
        if (decoded.length == 32) {
          return Uint8List.fromList(decoded);
        }
      } catch (_) {
        // Corrupted key entry — rotate below.
      }
    }
    final fresh = Uint8List.fromList(
      List<int>.generate(32, (_) => _random.nextInt(256)),
    );
    await writeSecret(alias, base64UrlEncode(fresh));
    return fresh;
  }

  @override
  Future<void> deleteMasterKey({
    String alias = KeyStore.defaultMasterKeyAlias,
  }) =>
      deleteSecret(alias);

  @override
  Future<String?> readSecret(String key) async {
    try {
      return await _channel
          .invokeMethod<String>('readSecret', <String, Object?>{'key': key});
    } on MissingPluginException {
      return _fallback[key];
    }
  }

  @override
  Future<void> writeSecret(String key, String value) async {
    try {
      await _channel.invokeMethod<void>(
        'writeSecret',
        <String, Object?>{'key': key, 'value': value},
      );
    } on MissingPluginException {
      _fallback[key] = value;
    }
  }

  @override
  Future<void> deleteSecret(String key) async {
    try {
      await _channel
          .invokeMethod<void>('deleteSecret', <String, Object?>{'key': key});
    } on MissingPluginException {
      _fallback.remove(key);
    }
  }

  @override
  Future<void> wipeAll() async {
    try {
      await _channel.invokeMethod<void>('wipeAll');
    } on MissingPluginException {
      // Clear fallback store below.
    } finally {
      _fallback.clear();
    }
  }
}

/// Deterministic in-memory [KeyStore] for fast, simulator-free tests.
///
/// Sharing the same [InMemoryKeyStore] across two queue instances pointing at
/// the same temp directory simulates process death + restart where OS Keychain
/// retains the master key while Dart heap state is discarded.
class InMemoryKeyStore implements KeyStore {
  final Map<String, String> _secrets = <String, String>{};
  final Map<String, Uint8List> _keys = <String, Uint8List>{};
  final Random _random;

  InMemoryKeyStore({Uint8List? initialMasterKey, Random? random})
      : _random = random ?? Random.secure() {
    if (initialMasterKey != null) {
      if (initialMasterKey.length != 32) {
        throw ArgumentError.value(
          initialMasterKey.length,
          'initialMasterKey',
          'Master key must be 32 bytes (256 bits).',
        );
      }
      _keys[KeyStore.defaultMasterKeyAlias] =
          Uint8List.fromList(initialMasterKey);
    }
  }

  bool hasSecret(String key) => _secrets.containsKey(key);
  bool hasMasterKey([String alias = KeyStore.defaultMasterKeyAlias]) =>
      _keys.containsKey(alias);
  int get secretCount => _secrets.length;

  @override
  Future<Uint8List> readOrCreateMasterKey({
    String alias = KeyStore.defaultMasterKeyAlias,
  }) async {
    final existing = _keys[alias];
    if (existing != null) {
      return Uint8List.fromList(existing);
    }
    final fresh = Uint8List.fromList(
      List<int>.generate(32, (_) => _random.nextInt(256)),
    );
    _keys[alias] = fresh;
    return Uint8List.fromList(fresh);
  }

  @override
  Future<void> deleteMasterKey({
    String alias = KeyStore.defaultMasterKeyAlias,
  }) async {
    final existing = _keys.remove(alias);
    if (existing != null) {
      existing.fillRange(0, existing.length, 0);
    }
  }

  @override
  Future<String?> readSecret(String key) async => _secrets[key];

  @override
  Future<void> writeSecret(String key, String value) async {
    _secrets[key] = value;
  }

  @override
  Future<void> deleteSecret(String key) async {
    _secrets.remove(key);
  }

  @override
  Future<void> wipeAll() async {
    for (final k in _keys.values) {
      k.fillRange(0, k.length, 0);
    }
    _keys.clear();
    _secrets.clear();
  }
}
