import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../screens/capture.dart';
import '../theme.dart';

/// Supported mobile capture workflows (Issue #23 AC1).
enum CaptureKind {
  receipt,
  document,
  assetPhoto;

  String get label => switch (this) {
        CaptureKind.receipt => 'Receipt',
        CaptureKind.document => 'Document',
        CaptureKind.assetPhoto => 'Asset / Vehicle Photo',
      };

  String get defaultCategory => switch (this) {
        CaptureKind.receipt => 'receipt',
        CaptureKind.document => 'document',
        CaptureKind.assetPhoto => 'photo',
      };

  List<String> get categoryOptions => switch (this) {
        CaptureKind.receipt => const <String>[
            'receipt',
            'invoice',
            'expense_receipt',
          ],
        CaptureKind.document => const <String>[
            'document',
            'contract',
            'insurance',
            'warranty',
            'manual',
            'identity',
          ],
        CaptureKind.assetPhoto => const <String>[
            'photo',
            'vehicle',
            'condition_report',
            'valuation',
          ],
      };

  static CaptureKind fromName(String? raw) {
    switch (raw?.toLowerCase()) {
      case 'document':
      case 'doc':
        return CaptureKind.document;
      case 'assetphoto':
      case 'asset_photo':
      case 'photo':
      case 'vehicle':
        return CaptureKind.assetPhoto;
      case 'receipt':
      default:
        return CaptureKind.receipt;
    }
  }
}

enum CaptureOrigin { camera, filePicker, photoLibrary }

class CaptureException implements Exception {
  final String code;
  final String message;
  const CaptureException(this.code, this.message);

  @override
  String toString() => '$code: $message';
}

/// Raw media payload returned by [MediaCaptureSource] before encryption/upload.
class CapturedMedia {
  final String fileName;
  final String mimeType;
  final Uint8List bytes;
  final DateTime capturedAt;
  final CaptureOrigin origin;

  const CapturedMedia({
    required this.fileName,
    required this.mimeType,
    required this.bytes,
    required this.capturedAt,
    required this.origin,
  });
}

/// Injectable device camera / file-picker boundary (Issue #23 AC1).
///
/// Backed by [MethodChannelMediaCaptureSource] (`com.kanzen.mobile/capture`) in
/// production and [FakeMediaCaptureSource] in deterministic unit/widget tests.
abstract class MediaCaptureSource {
  Future<CapturedMedia?> captureFromCamera({
    CaptureKind kind = CaptureKind.receipt,
  });

  Future<CapturedMedia?> pickFile({List<String>? allowedMimeTypes});
}

class MethodChannelMediaCaptureSource implements MediaCaptureSource {
  static const MethodChannel defaultChannel =
      MethodChannel('com.kanzen.mobile/capture');

  final MethodChannel _channel;
  const MethodChannelMediaCaptureSource({MethodChannel? channel})
      : _channel = channel ?? defaultChannel;

  @override
  Future<CapturedMedia?> captureFromCamera({
    CaptureKind kind = CaptureKind.receipt,
  }) async {
    try {
      final raw = await _channel.invokeMapMethod<String, Object?>(
        'captureCamera',
        <String, Object?>{'kind': kind.name},
      );
      if (raw == null) return null;
      return _decodeMedia(raw, CaptureOrigin.camera);
    } on MissingPluginException {
      throw const CaptureException(
        'camera_unavailable',
        'Device camera channel is not registered in this environment.',
      );
    } on PlatformException catch (e) {
      if (e.code == 'cancelled' || e.code == 'CANCELED') return null;
      throw CaptureException(
        e.code,
        e.message ?? 'Could not capture photo from camera.',
      );
    }
  }

  @override
  Future<CapturedMedia?> pickFile({List<String>? allowedMimeTypes}) async {
    try {
      final raw = await _channel.invokeMapMethod<String, Object?>(
        'pickFile',
        <String, Object?>{'allowedMimeTypes': allowedMimeTypes},
      );
      if (raw == null) return null;
      return _decodeMedia(raw, CaptureOrigin.filePicker);
    } on MissingPluginException {
      throw const CaptureException(
        'picker_unavailable',
        'Native file picker channel is not registered in this environment.',
      );
    } on PlatformException catch (e) {
      if (e.code == 'cancelled' || e.code == 'CANCELED') return null;
      throw CaptureException(
        e.code,
        e.message ?? 'Could not pick file.',
      );
    }
  }

  CapturedMedia _decodeMedia(
    Map<String, Object?> raw,
    CaptureOrigin defaultOrigin,
  ) {
    final fileName = (raw['fileName'] as String?) ?? 'capture.jpg';
    final mimeType = (raw['mimeType'] as String?) ?? 'image/jpeg';
    final rawBytes = raw['bytes'];
    final Uint8List bytes;
    if (rawBytes is Uint8List) {
      bytes = rawBytes;
    } else if (rawBytes is List<int>) {
      bytes = Uint8List.fromList(rawBytes);
    } else if (raw['bytesBase64'] is String) {
      bytes = Uint8List.fromList(base64Decode(raw['bytesBase64'] as String));
    } else {
      throw const CaptureException(
        'invalid_media',
        'Platform capture response did not contain media bytes.',
      );
    }
    final ts = raw['capturedAt'] is String
        ? DateTime.tryParse(raw['capturedAt'] as String)?.toUtc()
        : null;
    return CapturedMedia(
      fileName: fileName,
      mimeType: mimeType,
      bytes: bytes,
      capturedAt: ts ?? DateTime.now().toUtc(),
      origin: defaultOrigin,
    );
  }
}

/// Deterministic [MediaCaptureSource] for unit/widget tests and local Demo Mode.
class FakeMediaCaptureSource implements MediaCaptureSource {
  CapturedMedia? nextCameraCapture;
  CapturedMedia? nextFilePick;
  CaptureException? errorToThrow;

  int cameraCallCount = 0;
  int filePickCallCount = 0;

  FakeMediaCaptureSource({
    this.nextCameraCapture,
    this.nextFilePick,
    this.errorToThrow,
  });

  @override
  Future<CapturedMedia?> captureFromCamera({
    CaptureKind kind = CaptureKind.receipt,
  }) async {
    cameraCallCount++;
    if (errorToThrow != null) throw errorToThrow!;
    if (nextCameraCapture != null) return nextCameraCapture;
    final ext = kind == CaptureKind.document ? 'pdf' : 'jpg';
    final mime =
        kind == CaptureKind.document ? 'application/pdf' : 'image/jpeg';
    return CapturedMedia(
      fileName: '${kind.name}-sample.$ext',
      mimeType: mime,
      bytes: Uint8List.fromList(
        utf8.encode('kanzen-demo-${kind.name}-payload'),
      ),
      capturedAt: DateTime.utc(2026, 8, 15, 10, 0),
      origin: CaptureOrigin.camera,
    );
  }

  @override
  Future<CapturedMedia?> pickFile({List<String>? allowedMimeTypes}) async {
    filePickCallCount++;
    if (errorToThrow != null) throw errorToThrow!;
    return nextFilePick ??
        CapturedMedia(
          fileName: 'household-document.pdf',
          mimeType: 'application/pdf',
          bytes: Uint8List.fromList(utf8.encode('%PDF-1.7 kanzen-sample')),
          capturedAt: DateTime.utc(2026, 8, 15, 10, 5),
          origin: CaptureOrigin.filePicker,
        );
  }
}

/// Navigation seam used by Triage/Inventory/HomeShell FABs to launch capture.
abstract class CaptureSource {
  Future<void> capture(
    BuildContext context, {
    CaptureKind initialKind = CaptureKind.receipt,
    String? targetType,
    String? targetId,
  });
}

/// Production navigation capture launcher that opens [CaptureScreen].
class ScreenCaptureSource implements CaptureSource {
  const ScreenCaptureSource();

  @override
  Future<void> capture(
    BuildContext context, {
    CaptureKind initialKind = CaptureKind.receipt,
    String? targetType,
    String? targetId,
  }) async {
    await Navigator.of(context).push<void>(
      MaterialPageRoute<void>(
        builder: (_) => CaptureScreen(
          initialKind: initialKind,
          initialTargetType: targetType,
          initialTargetId: targetId,
        ),
      ),
    );
  }
}

/// Legacy informational sheet retained for explicit stub-mode tests.
class StubCaptureSource implements CaptureSource {
  const StubCaptureSource();

  @override
  Future<void> capture(
    BuildContext context, {
    CaptureKind initialKind = CaptureKind.receipt,
    String? targetType,
    String? targetId,
  }) async {
    await showModalBottomSheet<void>(
      context: context,
      backgroundColor: K.bgElev,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
      ),
      builder: (context) => Padding(
        padding: const EdgeInsets.fromLTRB(24, 20, 24, 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Icon(Icons.camera_alt_outlined, color: K.accent, size: 30),
            const SizedBox(height: 12),
            const Text('Capture',
                style: TextStyle(
                    fontSize: 18, fontWeight: FontWeight.w600, color: K.ink)),
            const SizedBox(height: 8),
            const Text(
              'On a device, the camera uploads the photo to S3 (the immutable '
              'original), the agent runs OCR + classification, and its proposal '
              'appears below in Triage for you to review — nothing is committed '
              'until you confirm.',
              style: TextStyle(color: K.ink3, fontSize: 13, height: 1.4),
            ),
            const SizedBox(height: 18),
            Align(
              alignment: Alignment.centerRight,
              child: FilledButton(
                onPressed: () => Navigator.of(context).pop(),
                style: FilledButton.styleFrom(
                    backgroundColor: K.accent, foregroundColor: K.accentInk),
                child: const Text('Got it'),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
