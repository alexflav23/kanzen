import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart';

import '../api/api_client.dart';
import '../api/kanzen_api.dart';
import '../security/envelope_cipher.dart';
import '../security/key_store.dart';
import 'capture_source.dart';

/// Queue item status lifecycle (Issue #23 AC2/AC3).
enum UploadStatus {
  pending('pending'),
  uploading('uploading'),
  retryScheduled('retry_scheduled'),
  failedPermanent('failed_permanent');

  final String wireName;
  const UploadStatus(this.wireName);

  static UploadStatus fromWire(String? raw) => switch (raw) {
        'uploading' => UploadStatus.uploading,
        'retry_scheduled' => UploadStatus.retryScheduled,
        'failed_permanent' => UploadStatus.failedPermanent,
        _ => UploadStatus.pending,
      };
}

/// Input payload passed to [EncryptedUploadQueue.enqueue].
class CaptureSubmission {
  final CaptureKind kind;
  final String title;
  final String fileName;
  final String mimeType;
  final Uint8List bytes;
  final String category;
  final String? targetType;
  final String? targetId;
  final String? propertyId;
  final String? merchant;
  final int? totalMinor;
  final String? currency;
  final String visibility;
  final String? idempotencyKey;

  CaptureSubmission({
    required this.kind,
    required this.title,
    required this.fileName,
    required this.mimeType,
    required this.bytes,
    String? category,
    this.targetType,
    this.targetId,
    this.propertyId,
    this.merchant,
    this.totalMinor,
    this.currency,
    this.visibility = 'household',
    this.idempotencyKey,
  }) : category = category ?? kind.defaultCategory;
}

/// Immutable snapshot of a queued upload item.
class UploadQueueItem {
  final String id;
  final String idempotencyKey;
  final String sha256;
  final CaptureKind kind;
  final String title;
  final String fileName;
  final String mimeType;
  final int sizeBytes;
  final String category;
  final String? targetType;
  final String? targetId;
  final String? propertyId;
  final String? merchant;
  final int? totalMinor;
  final String? currency;
  final String visibility;
  final UploadStatus status;
  final int attempts;
  final int maxAttempts;
  final DateTime? nextAttemptAt;
  final String? lastError;
  final DateTime createdAt;
  final String? uploadedDocumentId;
  final bool linkedTarget;
  final bool receiptCreated;

  const UploadQueueItem({
    required this.id,
    required this.idempotencyKey,
    required this.sha256,
    required this.kind,
    required this.title,
    required this.fileName,
    required this.mimeType,
    required this.sizeBytes,
    required this.category,
    required this.targetType,
    required this.targetId,
    required this.propertyId,
    required this.merchant,
    required this.totalMinor,
    required this.currency,
    required this.visibility,
    required this.status,
    required this.attempts,
    required this.maxAttempts,
    required this.nextAttemptAt,
    required this.lastError,
    required this.createdAt,
    this.uploadedDocumentId,
    this.linkedTarget = false,
    this.receiptCreated = false,
  });

  String get statusName => status.wireName;

  UploadQueueItem copyWith({
    UploadStatus? status,
    int? attempts,
    Object? nextAttemptAt = _sentinel,
    Object? lastError = _sentinel,
    Object? uploadedDocumentId = _sentinel,
    bool? linkedTarget,
    bool? receiptCreated,
  }) =>
      UploadQueueItem(
        id: id,
        idempotencyKey: idempotencyKey,
        sha256: sha256,
        kind: kind,
        title: title,
        fileName: fileName,
        mimeType: mimeType,
        sizeBytes: sizeBytes,
        category: category,
        targetType: targetType,
        targetId: targetId,
        propertyId: propertyId,
        merchant: merchant,
        totalMinor: totalMinor,
        currency: currency,
        visibility: visibility,
        status: status ?? this.status,
        attempts: attempts ?? this.attempts,
        maxAttempts: maxAttempts,
        nextAttemptAt: identical(nextAttemptAt, _sentinel)
            ? this.nextAttemptAt
            : nextAttemptAt as DateTime?,
        lastError: identical(lastError, _sentinel)
            ? this.lastError
            : lastError as String?,
        createdAt: createdAt,
        uploadedDocumentId: identical(uploadedDocumentId, _sentinel)
            ? this.uploadedDocumentId
            : uploadedDocumentId as String?,
        linkedTarget: linkedTarget ?? this.linkedTarget,
        receiptCreated: receiptCreated ?? this.receiptCreated,
      );

  Map<String, Object?> toJson() => <String, Object?>{
        'id': id,
        'idempotencyKey': idempotencyKey,
        'sha256': sha256,
        'kind': kind.name,
        'title': title,
        'fileName': fileName,
        'mimeType': mimeType,
        'sizeBytes': sizeBytes,
        'category': category,
        'targetType': targetType,
        'targetId': targetId,
        'propertyId': propertyId,
        'merchant': merchant,
        'totalMinor': totalMinor,
        'currency': currency,
        'visibility': visibility,
        'status': status.wireName,
        'attempts': attempts,
        'maxAttempts': maxAttempts,
        'nextAttemptAt': nextAttemptAt?.toUtc().toIso8601String(),
        'lastError': lastError,
        'createdAt': createdAt.toUtc().toIso8601String(),
        'uploadedDocumentId': uploadedDocumentId,
        'linkedTarget': linkedTarget,
        'receiptCreated': receiptCreated,
      };

  factory UploadQueueItem.fromJson(Map<String, dynamic> j) => UploadQueueItem(
        id: j['id'] as String,
        idempotencyKey: j['idempotencyKey'] as String,
        sha256: j['sha256'] as String,
        kind: CaptureKind.fromName(j['kind'] as String?),
        title: j['title'] as String,
        fileName: j['fileName'] as String,
        mimeType: j['mimeType'] as String,
        sizeBytes: (j['sizeBytes'] as num).toInt(),
        category: j['category'] as String,
        targetType: j['targetType'] as String?,
        targetId: j['targetId'] as String?,
        propertyId: j['propertyId'] as String?,
        merchant: j['merchant'] as String?,
        totalMinor: (j['totalMinor'] as num?)?.toInt(),
        currency: j['currency'] as String?,
        visibility: (j['visibility'] as String?) ?? 'household',
        status: UploadStatus.fromWire(j['status'] as String?),
        attempts: (j['attempts'] as num?)?.toInt() ?? 0,
        maxAttempts: (j['maxAttempts'] as num?)?.toInt() ?? 4,
        nextAttemptAt: j['nextAttemptAt'] == null
            ? null
            : DateTime.parse(j['nextAttemptAt'] as String).toUtc(),
        lastError: j['lastError'] as String?,
        createdAt: DateTime.parse(j['createdAt'] as String).toUtc(),
        uploadedDocumentId: j['uploadedDocumentId'] as String?,
        linkedTarget: (j['linkedTarget'] as bool?) ?? false,
        receiptCreated: (j['receiptCreated'] as bool?) ?? false,
      );
}

const Object _sentinel = Object();

class EnqueueOutcome {
  final UploadQueueItem? item;
  final String idempotencyKey;
  final String sha256;
  final bool deduplicated;
  final String? existingRemoteDocumentId;

  const EnqueueOutcome({
    required this.item,
    required this.idempotencyKey,
    required this.sha256,
    required this.deduplicated,
    this.existingRemoteDocumentId,
  });
}

/// Durable AES-256-GCM encrypted offline capture queue with deterministic
/// content-hash idempotency, bounded exponential backoff, and policy wipe
/// (Issue #23 AC2, AC3, AC4).
///
/// On-disk files use opaque random identifiers (`<uuid>.meta.kenc`,
/// `<uuid>.blob.kenc`, and `completed.ledger.kenc`). Neither filenames nor file
/// contents on disk ever store plaintext user strings or media bytes.
class EncryptedUploadQueue extends ChangeNotifier {
  static const String _ledgerFileName = 'completed.ledger.kenc';

  final Directory storageDirectory;
  final KeyStore keyStore;
  final KanzenApi Function() _apiProvider;
  final Future<void> Function(ApiException error)? onPolicyRevoked;
  final int maxAttempts;
  final Duration baseBackoff;
  final Duration maxBackoff;
  final DateTime Function() _clock;
  final EnvelopeCipher _cipher;
  final Random _random;

  final List<UploadQueueItem> _items = <UploadQueueItem>[];
  final Map<String, String> _completedLedger = <String, String>{};

  bool _initialized = false;
  Future<void>? _initFuture;
  Future<int>? _activeDrain;

  EncryptedUploadQueue({
    Directory? storageDirectory,
    required this.keyStore,
    required KanzenApi Function() apiProvider,
    this.onPolicyRevoked,
    this.maxAttempts = 4,
    this.baseBackoff = const Duration(seconds: 2),
    this.maxBackoff = const Duration(seconds: 60),
    DateTime Function()? clock,
    EnvelopeCipher? cipher,
    Random? random,
  })  : _apiProvider = apiProvider,
        _clock = clock ?? DateTime.now,
        _cipher = cipher ?? EnvelopeCipher(random: random),
        _random = random ?? Random.secure(),
        storageDirectory = storageDirectory ??
            Directory(
              '${Directory.systemTemp.path}/kanzen_queue_${DateTime.now().microsecondsSinceEpoch}_${Random().nextInt(1 << 20)}',
            );

  List<UploadQueueItem> get items => List<UploadQueueItem>.unmodifiable(_items);
  bool get hasPending => _items.isNotEmpty;
  int get pendingCount => _items.length;
  bool get isUploading => _items.any((i) => i.status == UploadStatus.uploading);

  static String computeSha256Hex(Uint8List bytes) =>
      sha256.convert(bytes).toString();

  static String computeIdempotencyKey({
    required CaptureKind kind,
    required String category,
    required String sha256Hex,
    String? targetType,
    String? targetId,
  }) {
    final canonical =
        'kanzen-capture-v1|${kind.name}|$category|${targetType ?? ''}|${targetId ?? ''}|$sha256Hex';
    final digest = sha256.convert(utf8.encode(canonical)).toString();
    return 'ik_${digest.substring(0, 32)}';
  }

  /// Loads and decrypts persisted queue state from [storageDirectory].
  /// Safe to call multiple times; recovers interrupted `uploading` items back
  /// to `pending` so post-crash retries proceed cleanly.
  Future<void> initialize() {
    if (_initialized) return Future<void>.value();
    return _initFuture ??= _doInitialize();
  }

  Future<void> _doInitialize() async {
    try {
      if (!storageDirectory.existsSync()) {
        _initialized = true;
        return;
      }

      final keyBytes = await keyStore.readOrCreateMasterKey();
      _items.clear();
      _completedLedger.clear();

      final ledgerFile = File('${storageDirectory.path}/$_ledgerFileName');
      if (ledgerFile.existsSync()) {
        try {
          final raw = ledgerFile.readAsBytesSync();
          final map = await _cipher.decryptJson(
            raw,
            keyBytes: keyBytes,
            aadContext: 'kanzen-queue-ledger-v1',
          );
          for (final entry in map.entries) {
            if (entry.value is String) {
              _completedLedger[entry.key] = entry.value as String;
            }
          }
        } catch (_) {
          // Corrupted or key-rotated ledger — delete safely.
          _safeDeleteSync(ledgerFile);
        }
      }

      final entities = storageDirectory.listSync();
      final loaded = <UploadQueueItem>[];
      for (final entity in entities) {
        if (entity is! File || !entity.path.endsWith('.meta.kenc')) continue;
        final fileName = entity.uri.pathSegments.last;
        final id = fileName.substring(0, fileName.length - '.meta.kenc'.length);
        final blobFile = _blobFile(id);
        if (!blobFile.existsSync()) {
          _safeDeleteSync(entity);
          continue;
        }
        try {
          final metaBytes = entity.readAsBytesSync();
          final jsonMap = await _cipher.decryptJson(
            metaBytes,
            keyBytes: keyBytes,
            aadContext: _metaAad(id),
          );
          var item = UploadQueueItem.fromJson(jsonMap);
          if (item.status == UploadStatus.uploading) {
            item = item.copyWith(status: UploadStatus.pending);
            await _persistMeta(item, keyBytes);
          }
          loaded.add(item);
        } catch (_) {
          // Tampered or unreadable after key wipe — discard unreadable files.
          _safeDeleteSync(entity);
          _safeDeleteSync(blobFile);
        }
      }

      loaded.sort((a, b) => a.createdAt.compareTo(b.createdAt));
      _items.addAll(loaded);
      _initialized = true;
      notifyListeners();
    } finally {
      _initFuture = null;
    }
  }

  /// Encrypts and persists [submission] to disk before adding to memory,
  /// deduplicating by deterministic `idempotencyKey` and `sha256`.
  Future<EnqueueOutcome> enqueue(CaptureSubmission submission) async {
    await initialize();
    final contentSha = computeSha256Hex(submission.bytes);
    final idemKey = submission.idempotencyKey ??
        computeIdempotencyKey(
          kind: submission.kind,
          category: submission.category,
          sha256Hex: contentSha,
          targetType: submission.targetType,
          targetId: submission.targetId,
        );

    final completedDocId = _completedLedger[idemKey];
    if (completedDocId != null) {
      return EnqueueOutcome(
        item: null,
        idempotencyKey: idemKey,
        sha256: contentSha,
        deduplicated: true,
        existingRemoteDocumentId: completedDocId,
      );
    }

    for (final existing in _items) {
      if (existing.idempotencyKey == idemKey) {
        return EnqueueOutcome(
          item: existing,
          idempotencyKey: idemKey,
          sha256: contentSha,
          deduplicated: true,
        );
      }
    }

    final id = _randomOpaqueId();
    final now = _clock().toUtc();
    final item = UploadQueueItem(
      id: id,
      idempotencyKey: idemKey,
      sha256: contentSha,
      kind: submission.kind,
      title: submission.title.trim().isEmpty
          ? submission.fileName
          : submission.title.trim(),
      fileName: submission.fileName,
      mimeType: submission.mimeType,
      sizeBytes: submission.bytes.length,
      category: submission.category,
      targetType: submission.targetType,
      targetId: submission.targetId,
      propertyId: submission.propertyId,
      merchant: submission.merchant,
      totalMinor: submission.totalMinor,
      currency: submission.currency,
      visibility: submission.visibility,
      status: UploadStatus.pending,
      attempts: 0,
      maxAttempts: maxAttempts,
      nextAttemptAt: null,
      lastError: null,
      createdAt: now,
    );

    if (!storageDirectory.existsSync()) {
      storageDirectory.createSync(recursive: true);
    }
    final keyBytes = await keyStore.readOrCreateMasterKey();
    final encryptedBlob = await _cipher.encrypt(
      submission.bytes,
      keyBytes: keyBytes,
      aadContext: _blobAad(id),
    );
    _blobFile(id).writeAsBytesSync(encryptedBlob, flush: true);
    await _persistMeta(item, keyBytes);

    _items.add(item);
    notifyListeners();
    return EnqueueOutcome(
      item: item,
      idempotencyKey: idemKey,
      sha256: contentSha,
      deduplicated: false,
    );
  }

  /// Processes all `pending` and due `retry_scheduled` entries. Returns the
  /// number of entries successfully uploaded and removed from the queue.
  Future<int> processDue({bool ignoreSchedule = false}) async {
    await initialize();
    if (_activeDrain != null) return _activeDrain!;
    final future = _doProcessDue(ignoreSchedule: ignoreSchedule);
    _activeDrain = future;
    try {
      return await future;
    } finally {
      if (identical(_activeDrain, future)) {
        _activeDrain = null;
      }
    }
  }

  Future<int> _doProcessDue({required bool ignoreSchedule}) async {
    var uploadedCount = 0;
    final now = _clock().toUtc();
    final snapshot = List<UploadQueueItem>.from(_items);

    for (final candidate in snapshot) {
      final idx = _items.indexWhere((x) => x.id == candidate.id);
      if (idx == -1) continue;
      final current = _items[idx];

      final isDue = switch (current.status) {
        UploadStatus.pending => true,
        UploadStatus.retryScheduled => ignoreSchedule ||
            current.nextAttemptAt == null ||
            !now.isBefore(current.nextAttemptAt!),
        UploadStatus.uploading || UploadStatus.failedPermanent => false,
      };
      if (!isDue) continue;

      final keyBytes = await keyStore.readOrCreateMasterKey();
      final uploadingItem = current.copyWith(status: UploadStatus.uploading);
      _replaceInMemory(uploadingItem);
      await _persistMeta(uploadingItem, keyBytes);

      Uint8List clearBytes;
      try {
        final encBlob = _blobFile(uploadingItem.id).readAsBytesSync();
        clearBytes = await _cipher.decrypt(
          encBlob,
          keyBytes: keyBytes,
          aadContext: _blobAad(uploadingItem.id),
        );
      } catch (e) {
        final failed = uploadingItem.copyWith(
          status: UploadStatus.failedPermanent,
          attempts: uploadingItem.attempts + 1,
          nextAttemptAt: null,
          lastError: 'Encrypted payload unreadable: $e',
        );
        _replaceInMemory(failed);
        await _persistMeta(failed, keyBytes);
        continue;
      }

      var progressItem = uploadingItem;
      try {
        final api = _apiProvider();

        // Step 1: Upload immutable original document if not already checkpointed.
        var docId = progressItem.uploadedDocumentId;
        if (docId == null || docId.isEmpty) {
          final doc = await api.uploadDocument(
            name: progressItem.fileName,
            category: progressItem.category,
            contentType: progressItem.mimeType,
            contentBase64: base64Encode(clearBytes),
            sha256: progressItem.sha256,
            idempotencyKey: progressItem.idempotencyKey,
            visibility: progressItem.visibility,
            propertyId: progressItem.propertyId,
          );
          docId = doc.id;
          progressItem = progressItem.copyWith(uploadedDocumentId: docId);
          _replaceInMemory(progressItem);
          await _persistMeta(progressItem, keyBytes);
        }

        // Step 2: Attach polymorphic target link if requested.
        if (progressItem.targetType != null &&
            progressItem.targetType!.isNotEmpty &&
            progressItem.targetId != null &&
            progressItem.targetId!.isNotEmpty &&
            !progressItem.linkedTarget) {
          await api.linkDocument(
            documentId: docId,
            targetType: progressItem.targetType!,
            targetId: progressItem.targetId!,
            role: progressItem.kind == CaptureKind.assetPhoto ? 'photo' : null,
            idempotencyKey: '${progressItem.idempotencyKey}:link',
          );
          progressItem = progressItem.copyWith(linkedTarget: true);
          _replaceInMemory(progressItem);
          await _persistMeta(progressItem, keyBytes);
        }

        // Step 3: Create/propose OCR receipt if kind == receipt.
        if (progressItem.kind == CaptureKind.receipt &&
            !progressItem.receiptCreated) {
          await api.createReceipt(
            documentId: docId,
            sha256: progressItem.sha256,
            idempotencyKey: '${progressItem.idempotencyKey}:receipt',
            merchant: progressItem.merchant ?? progressItem.title,
            totalMinor: progressItem.totalMinor,
            currency: progressItem.currency ?? 'GBP',
          );
          progressItem = progressItem.copyWith(receiptCreated: true);
        }

        // Completed: delete encrypted payload files & record dedup key.
        _safeDeleteSync(_metaFile(progressItem.id));
        _safeDeleteSync(_blobFile(progressItem.id));
        _items.removeWhere((x) => x.id == progressItem.id);
        _completedLedger[progressItem.idempotencyKey] = docId;
        await _persistLedger(keyBytes);
        uploadedCount++;
        notifyListeners();
      } on ApiException catch (e) {
        if (e.unauthorized || e.forbidden) {
          // Issue #23 AC4: policy wipe on 401/403 revocation.
          await wipe();
          if (onPolicyRevoked != null) {
            await onPolicyRevoked!(e);
          }
          return uploadedCount;
        }

        final nextAttempts = progressItem.attempts + 1;
        if (!e.isTransient || nextAttempts >= progressItem.maxAttempts) {
          final failed = progressItem.copyWith(
            status: UploadStatus.failedPermanent,
            attempts: nextAttempts,
            nextAttemptAt: null,
            lastError: e.detail,
          );
          _replaceInMemory(failed);
          await _persistMeta(failed, keyBytes);
        } else {
          final delay = computeBackoffDelay(nextAttempts);
          final retryItem = progressItem.copyWith(
            status: UploadStatus.retryScheduled,
            attempts: nextAttempts,
            nextAttemptAt: _clock().toUtc().add(delay),
            lastError: e.detail,
          );
          _replaceInMemory(retryItem);
          await _persistMeta(retryItem, keyBytes);
        }
      } catch (e) {
        final nextAttempts = progressItem.attempts + 1;
        final exhausted = nextAttempts >= progressItem.maxAttempts;
        final updated = progressItem.copyWith(
          status: exhausted
              ? UploadStatus.failedPermanent
              : UploadStatus.retryScheduled,
          attempts: nextAttempts,
          nextAttemptAt: exhausted
              ? null
              : _clock().toUtc().add(computeBackoffDelay(nextAttempts)),
          lastError: e.toString(),
        );
        _replaceInMemory(updated);
        await _persistMeta(updated, keyBytes);
      }
    }

    return uploadedCount;
  }

  /// Bounded exponential backoff: `min(maxBackoff, baseBackoff * 2^(attempt-1))`.
  Duration computeBackoffDelay(int attempt) {
    final shift = (attempt - 1).clamp(0, 16);
    final millis = baseBackoff.inMilliseconds * (1 << shift);
    final capped = min(millis, maxBackoff.inMilliseconds);
    return Duration(milliseconds: capped);
  }

  /// Manually retries a single queued item (resets `failed_permanent` attempts).
  Future<void> retryItem(String id) async {
    await initialize();
    final idx = _items.indexWhere((x) => x.id == id);
    if (idx == -1) return;
    final current = _items[idx];
    final reset = current.copyWith(
      status: UploadStatus.pending,
      attempts:
          current.status == UploadStatus.failedPermanent ? 0 : current.attempts,
      nextAttemptAt: null,
      lastError: null,
    );
    _items[idx] = reset;
    final keyBytes = await keyStore.readOrCreateMasterKey();
    await _persistMeta(reset, keyBytes);
    notifyListeners();
    await processDue(ignoreSchedule: true);
  }

  /// Manually retries all `retry_scheduled` and `failed_permanent` items.
  Future<void> retryAll() async {
    await initialize();
    final keyBytes = await keyStore.readOrCreateMasterKey();
    var changed = false;
    for (var i = 0; i < _items.length; i++) {
      final item = _items[i];
      if (item.status == UploadStatus.retryScheduled ||
          item.status == UploadStatus.failedPermanent) {
        final reset = item.copyWith(
          status: UploadStatus.pending,
          attempts:
              item.status == UploadStatus.failedPermanent ? 0 : item.attempts,
          nextAttemptAt: null,
          lastError: null,
        );
        _items[i] = reset;
        await _persistMeta(reset, keyBytes);
        changed = true;
      }
    }
    if (changed) notifyListeners();
    await processDue(ignoreSchedule: true);
  }

  /// Discards a single queued entry and deletes its encrypted files from disk.
  Future<void> discardItem(String id) async {
    await initialize();
    _items.removeWhere((x) => x.id == id);
    _safeDeleteSync(_metaFile(id));
    _safeDeleteSync(_blobFile(id));
    notifyListeners();
  }

  /// Cryptographically erases the master key and deletes every encrypted file
  /// in [storageDirectory] (Issue #23 AC4: sign-out / 401 / 403 wipe).
  Future<void> wipe() async {
    _items.clear();
    _completedLedger.clear();
    await keyStore.deleteMasterKey();
    if (storageDirectory.existsSync()) {
      final children = storageDirectory.listSync();
      for (final child in children) {
        _safeDeleteSync(child);
      }
    }
    notifyListeners();
  }

  void _replaceInMemory(UploadQueueItem updated) {
    final idx = _items.indexWhere((x) => x.id == updated.id);
    if (idx != -1) {
      _items[idx] = updated;
      notifyListeners();
    }
  }

  Future<void> _persistMeta(UploadQueueItem item, Uint8List keyBytes) async {
    if (!storageDirectory.existsSync()) {
      storageDirectory.createSync(recursive: true);
    }
    final enc = await _cipher.encryptJson(
      item.toJson(),
      keyBytes: keyBytes,
      aadContext: _metaAad(item.id),
    );
    _metaFile(item.id).writeAsBytesSync(enc, flush: true);
  }

  Future<void> _persistLedger(Uint8List keyBytes) async {
    if (!storageDirectory.existsSync()) {
      storageDirectory.createSync(recursive: true);
    }
    final enc = await _cipher.encryptJson(
      Map<String, Object?>.from(_completedLedger),
      keyBytes: keyBytes,
      aadContext: 'kanzen-queue-ledger-v1',
    );
    final file = File('${storageDirectory.path}/$_ledgerFileName');
    file.writeAsBytesSync(enc, flush: true);
  }

  File _metaFile(String id) => File('${storageDirectory.path}/$id.meta.kenc');
  File _blobFile(String id) => File('${storageDirectory.path}/$id.blob.kenc');

  static String _metaAad(String id) => 'kanzen-queue-meta-v1:$id';
  static String _blobAad(String id) => 'kanzen-queue-blob-v1:$id';

  String _randomOpaqueId() {
    final bytes = List<int>.generate(16, (_) => _random.nextInt(256));
    final sb = StringBuffer();
    for (final b in bytes) {
      sb.write(b.toRadixString(16).padLeft(2, '0'));
    }
    return sb.toString();
  }

  void _safeDeleteSync(FileSystemEntity entity) {
    try {
      if (entity.existsSync()) {
        entity.deleteSync(recursive: true);
      }
    } catch (_) {
      // Ignore concurrent deletion races.
    }
  }
}
