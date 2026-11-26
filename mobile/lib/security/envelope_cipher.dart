import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';
import 'package:cryptography/cryptography.dart';

/// Thrown when an encrypted offline-queue envelope is malformed, truncated, or
/// fails AES-256-GCM authentication (tampered ciphertext, wrong key, or wrong AAD).
class CipherIntegrityException implements Exception {
  final String message;
  const CipherIntegrityException(this.message);

  @override
  String toString() => 'CipherIntegrityException: $message';
}

/// Authenticated symmetric envelope cipher (AES-256-GCM) used to encrypt both
/// offline-queue metadata and raw media payloads at rest.
///
/// Wire format:
/// - Bytes 0..3   : ASCII magic `'KZ01'` (`[0x4B, 0x5A, 0x30, 0x31]`)
/// - Bytes 4..15  : 96-bit (12-byte) cryptographically random nonce
/// - Bytes 16..31 : 128-bit (16-byte) AES-GCM authentication tag
/// - Bytes 32..N  : Ciphertext
class EnvelopeCipher {
  static const List<int> _magic = <int>[0x4B, 0x5A, 0x30, 0x31]; // 'KZ01'
  static const int _nonceLength = 12;
  static const int _macLength = 16;
  static const int _headerLength = 4 + _nonceLength + _macLength;

  final AesGcm _aesGcm = AesGcm.with256bits();
  final Random _random;

  EnvelopeCipher({Random? random}) : _random = random ?? Random.secure();

  /// Encrypts [plaintext] under [keyBytes] (must be 32 bytes) and binds optional
  /// [aadContext] as additional authenticated data so envelopes cannot be
  /// transplanted across queue records.
  Future<Uint8List> encrypt(
    Uint8List plaintext, {
    required Uint8List keyBytes,
    String aadContext = 'kanzen-offline-v1',
  }) async {
    if (keyBytes.length != 32) {
      throw ArgumentError.value(
        keyBytes.length,
        'keyBytes',
        'AES-256-GCM requires a 32-byte key.',
      );
    }
    final nonce = List<int>.generate(_nonceLength, (_) => _random.nextInt(256));
    final secretBox = await _aesGcm.encrypt(
      plaintext,
      secretKey: SecretKey(keyBytes),
      nonce: nonce,
      aad: utf8.encode(aadContext),
    );

    final out = BytesBuilder(copy: false)
      ..add(_magic)
      ..add(secretBox.nonce)
      ..add(secretBox.mac.bytes)
      ..add(secretBox.cipherText);
    return out.toBytes();
  }

  /// Decrypts and authenticates an [envelope] produced by [encrypt].
  Future<Uint8List> decrypt(
    Uint8List envelope, {
    required Uint8List keyBytes,
    String aadContext = 'kanzen-offline-v1',
  }) async {
    if (keyBytes.length != 32) {
      throw ArgumentError.value(
        keyBytes.length,
        'keyBytes',
        'AES-256-GCM requires a 32-byte key.',
      );
    }
    if (envelope.length < _headerLength) {
      throw const CipherIntegrityException('Envelope shorter than header.');
    }
    for (var i = 0; i < _magic.length; i++) {
      if (envelope[i] != _magic[i]) {
        throw const CipherIntegrityException('Invalid envelope magic header.');
      }
    }
    final nonce = envelope.sublist(4, 4 + _nonceLength);
    final macBytes =
        envelope.sublist(4 + _nonceLength, 4 + _nonceLength + _macLength);
    final cipherText = envelope.sublist(_headerLength);

    try {
      final clear = await _aesGcm.decrypt(
        SecretBox(cipherText, nonce: nonce, mac: Mac(macBytes)),
        secretKey: SecretKey(keyBytes),
        aad: utf8.encode(aadContext),
      );
      return Uint8List.fromList(clear);
    } on SecretBoxAuthenticationError {
      throw const CipherIntegrityException(
        'Envelope failed AES-256-GCM authentication.',
      );
    } catch (e) {
      throw CipherIntegrityException('Envelope decryption failed: $e');
    }
  }

  Future<Uint8List> encryptJson(
    Map<String, Object?> jsonMap, {
    required Uint8List keyBytes,
    String aadContext = 'kanzen-offline-v1',
  }) =>
      encrypt(
        Uint8List.fromList(utf8.encode(jsonEncode(jsonMap))),
        keyBytes: keyBytes,
        aadContext: aadContext,
      );

  Future<Map<String, dynamic>> decryptJson(
    Uint8List envelope, {
    required Uint8List keyBytes,
    String aadContext = 'kanzen-offline-v1',
  }) async {
    final clear = await decrypt(
      envelope,
      keyBytes: keyBytes,
      aadContext: aadContext,
    );
    final decoded = jsonDecode(utf8.decode(clear));
    if (decoded is! Map<String, dynamic>) {
      throw const CipherIntegrityException(
          'Decrypted payload is not a JSON map.');
    }
    return decoded;
  }
}
