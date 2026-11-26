import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

import 'package:kanzen_mobile/api/api_client.dart';
import 'package:kanzen_mobile/api/kanzen_api.dart';
import 'package:kanzen_mobile/capture/capture_source.dart';
import 'package:kanzen_mobile/capture/encrypted_upload_queue.dart';
import 'package:kanzen_mobile/security/envelope_cipher.dart';
import 'package:kanzen_mobile/security/key_store.dart';
import 'package:kanzen_mobile/state/session.dart';
import 'support.dart';

void main() {
  group('MediaCaptureSource & EncryptedUploadQueue (#23 AC1–AC4)', () {
    test('MethodChannelMediaCaptureSource invokes com.kanzen.mobile/capture',
        () async {
      TestWidgetsFlutterBinding.ensureInitialized();
      final calls = <MethodCall>[];
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(
        MethodChannelMediaCaptureSource.defaultChannel,
        (call) async {
          calls.add(call);
          if (call.method == 'captureCamera') {
            return <String, Object?>{
              'fileName': 'receipt-camera.jpg',
              'mimeType': 'image/jpeg',
              'bytes': Uint8List.fromList(<int>[1, 2, 3, 4]),
              'capturedAt': '2026-09-01T09:00:00Z',
            };
          }
          if (call.method == 'pickFile') {
            return <String, Object?>{
              'fileName': 'policy.pdf',
              'mimeType': 'application/pdf',
              'bytesBase64': base64Encode(<int>[9, 8, 7]),
            };
          }
          return null;
        },
      );
      addTearDown(() {
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(
          MethodChannelMediaCaptureSource.defaultChannel,
          null,
        );
      });

      const source = MethodChannelMediaCaptureSource();
      final photo = await source.captureFromCamera(kind: CaptureKind.receipt);
      expect(photo, isNotNull);
      expect(photo!.fileName, 'receipt-camera.jpg');
      expect(photo.bytes, <int>[1, 2, 3, 4]);
      expect(calls.first.method, 'captureCamera');

      final file =
          await source.pickFile(allowedMimeTypes: <String>['application/pdf']);
      expect(file, isNotNull);
      expect(file!.fileName, 'policy.pdf');
      expect(file.bytes, <int>[9, 8, 7]);
      expect(calls.last.method, 'pickFile');
    });

    test(
        'EnvelopeCipher AES-256-GCM encrypts payload and rejects tampered ciphertext/AAD',
        () async {
      final cipher = EnvelopeCipher();
      final key = Uint8List.fromList(List<int>.generate(32, (i) => i + 1));
      final clear = Uint8List.fromList(utf8.encode('top-secret-family-ledger'));

      final encrypted = await cipher.encrypt(
        clear,
        keyBytes: key,
        aadContext: 'item-1',
      );
      expect(utf8.decode(encrypted, allowMalformed: true),
          isNot(contains('top-secret-family-ledger')));

      final roundTrip = await cipher.decrypt(
        encrypted,
        keyBytes: key,
        aadContext: 'item-1',
      );
      expect(roundTrip, clear);

      // Wrong AAD context fails authentication.
      await expectLater(
        cipher.decrypt(encrypted, keyBytes: key, aadContext: 'item-2'),
        throwsA(isA<CipherIntegrityException>()),
      );

      // Flipping a single ciphertext byte fails authentication.
      final tampered = Uint8List.fromList(encrypted);
      tampered[tampered.length - 1] ^= 0xFF;
      await expectLater(
        cipher.decrypt(tampered, keyBytes: key, aadContext: 'item-1'),
        throwsA(isA<CipherIntegrityException>()),
      );
    });

    test(
        'queues offline without leaking plaintext on disk, survives simulated process restart, syncs once online, and prevents duplicate uploads',
        () async {
      final tempDir =
          await Directory.systemTemp.createTemp('kanzen_queue_restart_test_');
      addTearDown(() async {
        if (await tempDir.exists()) await tempDir.delete(recursive: true);
      });

      // Shared KeyStore simulates OS Keychain surviving process termination.
      final sharedKeyStore = InMemoryKeyStore();
      var online = false;
      final uploadedDocs = <Map<String, dynamic>>[];
      final createdReceipts = <Map<String, dynamic>>[];

      KanzenApi buildApi() => KanzenApi(
            ApiClient(
              baseUrl: 'http://test',
              token: 'valid-jwt',
              httpClient: MockClient((req) async {
                if (!online) {
                  throw const SocketException('No internet');
                }
                if (req.method == 'POST' && req.url.path == '/api/documents') {
                  final body = jsonDecode(req.body) as Map<String, dynamic>;
                  body['headerIdempotencyKey'] = req.headers['Idempotency-Key'];
                  uploadedDocs.add(body);
                  return http.Response(
                    jsonEncode(<String, Object?>{
                      'document': <String, Object?>{
                        'id': 'doc-101',
                        'name': body['name'],
                        'category': body['category'],
                        'sha256': body['sha256'],
                      },
                      'deduped': false,
                    }),
                    200,
                  );
                }
                if (req.method == 'POST' && req.url.path == '/api/receipts') {
                  final body = jsonDecode(req.body) as Map<String, dynamic>;
                  createdReceipts.add(body);
                  return http.Response(
                    jsonEncode(<String, Object?>{
                      'receipt': <String, Object?>{
                        'id': 'rcpt-202',
                        'kind': 'receipt',
                        'merchant': body['merchant'],
                        'totalMinor': body['totalMinor'],
                        'currency': body['currency'],
                        'status': 'proposed',
                      },
                      'lines': const <Object>[],
                    }),
                    200,
                  );
                }
                return http.Response('{}', 404);
              }),
            ),
          );

      var clockNow = DateTime.utc(2026, 9, 2, 8, 0);
      final queue1 = EncryptedUploadQueue(
        storageDirectory: tempDir,
        keyStore: sharedKeyStore,
        apiProvider: buildApi,
        clock: () => clockNow,
      );

      const secretFileName = 'secret-harrods-jewelry-receipt.jpg';
      const secretTitle = 'Harrods Vault Receipt';
      const secretContent = 'HARRODS-PRIVATE-CLIENT-INVOICE-998877';
      final mediaBytes = Uint8List.fromList(utf8.encode(secretContent));

      final submission = CaptureSubmission(
        kind: CaptureKind.receipt,
        title: secretTitle,
        fileName: secretFileName,
        mimeType: 'image/jpeg',
        bytes: mediaBytes,
        merchant: 'Harrods',
        totalMinor: 245000,
        currency: 'GBP',
      );

      final enqueued = await queue1.enqueue(submission);
      expect(enqueued.deduplicated, isFalse);
      expect(queue1.pendingCount, 1);

      // Duplicate submission while queued is deduplicated by idempotencyKey/sha256.
      final dupWhilePending = await queue1.enqueue(submission);
      expect(dupWhilePending.deduplicated, isTrue);
      expect(queue1.pendingCount, 1);

      // Attempt upload while offline → transitions to retry_scheduled with backoff.
      final syncedOffline = await queue1.processDue();
      expect(syncedOffline, 0);
      expect(queue1.items.single.status, UploadStatus.retryScheduled);
      expect(queue1.items.single.attempts, 1);
      expect(queue1.items.single.nextAttemptAt, isNotNull);

      // Verify on-disk encryption: neither file names nor raw file bytes contain
      // plaintext filenames, titles, merchants, or payload bytes!
      final diskFiles = tempDir.listSync().whereType<File>().toList();
      expect(diskFiles.length, 2); // <opaque>.meta.kenc + <opaque>.blob.kenc
      for (final f in diskFiles) {
        final name = f.uri.pathSegments.last;
        expect(name.toLowerCase(), isNot(contains('harrods')));
        expect(name.toLowerCase(), isNot(contains('receipt')));
        final rawText = utf8.decode(f.readAsBytesSync(), allowMalformed: true);
        expect(rawText, isNot(contains(secretFileName)));
        expect(rawText, isNot(contains(secretTitle)));
        expect(rawText, isNot(contains(secretContent)));
        expect(rawText, isNot(contains('Harrods')));
      }

      // Simulate process death: discard queue1 and instantiate queue2 from same tempDir!
      queue1.dispose();
      clockNow = clockNow.add(const Duration(seconds: 10));
      final queue2 = EncryptedUploadQueue(
        storageDirectory: tempDir,
        keyStore: sharedKeyStore,
        apiProvider: buildApi,
        clock: () => clockNow,
      );
      addTearDown(queue2.dispose);

      await queue2.initialize();
      expect(queue2.pendingCount, 1);
      expect(queue2.items.single.title, secretTitle);
      expect(queue2.items.single.idempotencyKey, enqueued.idempotencyKey);
      expect(queue2.items.single.sha256, enqueued.sha256);

      // Connectivity returns → queue2 uploads document + receipt exactly once!
      online = true;
      final syncedOnline = await queue2.processDue();
      expect(syncedOnline, 1);
      expect(queue2.pendingCount, 0);
      expect(uploadedDocs.length, 1);
      expect(createdReceipts.length, 1);
      expect(
        uploadedDocs.single['headerIdempotencyKey'],
        enqueued.idempotencyKey,
      );
      expect(uploadedDocs.single['sha256'], enqueued.sha256);

      // Submitting the exact same capture again after upload is also deduplicated
      // via the encrypted completed ledger (surviving restart too!).
      final dupAfterComplete = await queue2.enqueue(submission);
      expect(dupAfterComplete.deduplicated, isTrue);
      expect(dupAfterComplete.existingRemoteDocumentId, 'doc-101');
      expect(uploadedDocs.length, 1);
    });

    test('enforces bounded retry exhaustion and policy wipe on 403 revocation',
        () async {
      final tempDir =
          await Directory.systemTemp.createTemp('kanzen_queue_retry_test_');
      addTearDown(() async {
        if (await tempDir.exists()) await tempDir.delete(recursive: true);
      });

      var now = DateTime.utc(2026, 9, 2, 10, 0);
      var returnStatus = 503;

      final keyStore = InMemoryKeyStore();
      var policyRevokedCalled = false;
      final queue = EncryptedUploadQueue(
        storageDirectory: tempDir,
        keyStore: keyStore,
        maxAttempts: 3,
        baseBackoff: const Duration(seconds: 2),
        maxBackoff: const Duration(seconds: 10),
        clock: () => now,
        onPolicyRevoked: (_) async {
          policyRevokedCalled = true;
        },
        apiProvider: () => KanzenApi(
          ApiClient(
            baseUrl: 'http://test',
            token: 'tok',
            httpClient: MockClient((_) async => http.Response(
                  jsonEncode(<String, String>{
                    'code': returnStatus == 403 ? 'forbidden' : 'unavailable',
                    'detail': 'status $returnStatus',
                  }),
                  returnStatus,
                )),
          ),
        ),
      );
      addTearDown(queue.dispose);

      await queue.enqueue(
        CaptureSubmission(
          kind: CaptureKind.document,
          title: 'Insurance Schedule',
          fileName: 'schedule.pdf',
          mimeType: 'application/pdf',
          bytes: Uint8List.fromList(utf8.encode('pdf-1')),
        ),
      );

      // Attempt 1 → retry_scheduled (+2s)
      await queue.processDue();
      expect(queue.items.single.statusName, 'retry_scheduled');
      expect(queue.items.single.attempts, 1);
      expect(
        queue.items.single.nextAttemptAt,
        DateTime.utc(2026, 9, 2, 10, 0, 2),
      );

      // Attempt 2 → retry_scheduled (+4s)
      now = now.add(const Duration(seconds: 3));
      await queue.processDue();
      expect(queue.items.single.statusName, 'retry_scheduled');
      expect(queue.items.single.attempts, 2);

      // Attempt 3 → maxAttempts (3) reached → failed_permanent!
      now = now.add(const Duration(seconds: 5));
      await queue.processDue();
      expect(queue.items.single.statusName, 'failed_permanent');
      expect(queue.items.single.attempts, 3);
      expect(queue.items.single.nextAttemptAt, isNull);

      // Subsequent automatic processDue skips failed_permanent items.
      now = now.add(const Duration(minutes: 5));
      await queue.processDue();
      expect(queue.items.single.attempts, 3);

      // Manual retry when backend returns 403 triggers AC4 policy wipe!
      returnStatus = 403;
      await queue.retryItem(queue.items.single.id);
      expect(policyRevokedCalled, isTrue);
      expect(queue.pendingCount, 0);
      expect(tempDir.listSync(), isEmpty);
    });

    testWidgets(
        'CaptureScreen supports Asset Photo link + PendingUploadsBanner manual retry & discard',
        (tester) async {
      final tempDir =
          Directory.systemTemp.createTempSync('kanzen_capture_widget_test_');
      addTearDown(() {
        if (tempDir.existsSync()) tempDir.deleteSync(recursive: true);
      });

      var online = false;
      final linkedTargets = <Map<String, dynamic>>[];

      final fakeCapture = FakeMediaCaptureSource(
        nextCameraCapture: CapturedMedia(
          fileName: 'db5-chassis.jpg',
          mimeType: 'image/jpeg',
          bytes: Uint8List.fromList(utf8.encode('aston-martin-photo-bytes')),
          capturedAt: DateTime.utc(2026, 9, 2, 11, 0),
          origin: CaptureOrigin.camera,
        ),
      );

      final client = ApiClient(
        baseUrl: 'http://test',
        httpClient: MockClient((req) async {
          if (req.url.path == '/api/me') {
            return http.Response(jsonEncode(principalMe), 200);
          }
          if (req.url.path == '/api/dashboard') {
            return http.Response(
              jsonEncode(<String, int>{
                'pendingApprovals': 0,
                'properties': 1,
                'assets': 1,
                'expiringPermits': 0,
              }),
              200,
            );
          }
          if (req.url.path == '/api/assets') {
            return http.Response(
              jsonEncode(<Object>[
                <String, Object?>{
                  'id': 'asset-db5',
                  'title': 'Aston Martin DB5',
                  'maker': 'Aston Martin',
                  'ownershipStatus': 'owned',
                  'acquisitionCostMinor': 65000000,
                  'acquisitionCurrency': 'GBP',
                }
              ]),
              200,
            );
          }
          if (!online) {
            throw const SocketException('Offline');
          }
          if (req.method == 'POST' && req.url.path == '/api/documents') {
            return http.Response(
              jsonEncode(<String, Object?>{
                'document': <String, Object?>{
                  'id': 'doc-db5',
                  'name': 'db5-chassis.jpg',
                  'category': 'photo',
                  'sha256': 'abc',
                },
                'deduped': false,
              }),
              200,
            );
          }
          if (req.method == 'POST' &&
              req.url.path == '/api/documents/doc-db5/links') {
            linkedTargets.add(jsonDecode(req.body) as Map<String, dynamic>);
            return http.Response('{"ok":true}', 200);
          }
          return http.Response('{}', 404);
        }),
      );

      final session = Session(
        client,
        keyStore: InMemoryKeyStore(),
        mediaCaptureSource: fakeCapture,
        uploadQueueDirectory: tempDir,
      );

      await pumpApp(tester, session);

      // Navigate to Inventory and launch Asset Photo capture.
      await openTab(tester, 'Inventory');
      await tester.tap(find.byKey(const Key('inventory-capture-photo-button')));
      await tester.pumpAndSettle();

      // Capture photo from camera, enter target asset ID, and save while offline.
      await tester.tap(find.byKey(const Key('capture-camera-button')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('capture-preview-card')), findsOneWidget);

      await tester.enterText(
        find.byKey(const Key('capture-title-input')),
        'DB5 Chassis Plate',
      );
      await tester.scrollUntilVisible(
        find.byKey(const Key('capture-target-id-input')),
        120,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.enterText(
        find.byKey(const Key('capture-target-id-input')),
        'asset-db5',
      );
      await tester.tap(find.byKey(const Key('capture-submit-button')));
      await tester.pumpAndSettle();

      expect(
        find.textContaining('Saved to encrypted offline queue'),
        findsOneWidget,
      );
      expect(session.uploadQueue.pendingCount, 1);

      // Return to shell: PendingUploadsBanner is visible!
      await tester.pageBack();
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('pending-uploads-banner')), findsOneWidget);

      // Open the Pending Uploads sheet, turn online, and tap manual Retry.
      await tester.tap(find.byKey(const Key('pending-uploads-banner')));
      await tester.pumpAndSettle();
      expect(find.text('Pending Uploads'), findsOneWidget);
      expect(find.text('DB5 Chassis Plate'), findsOneWidget);

      online = true;
      final itemId = session.uploadQueue.items.single.id;
      await tester.tap(find.byKey(Key('retry-upload-$itemId')));
      await tester.pumpAndSettle();

      expect(session.uploadQueue.pendingCount, 0);
      expect(linkedTargets.length, 1);
      expect(linkedTargets.single['targetType'], 'asset');
      expect(linkedTargets.single['targetId'], 'asset-db5');
      expect(linkedTargets.single['role'], 'photo');

      // Dismiss bottom sheet, enqueue two more items while offline: discard one
      // via the Pending Uploads sheet and wipe the remaining one via signOut().
      Navigator.of(tester.element(find.text('Pending Uploads'))).pop();
      await tester.pumpAndSettle();

      online = false;
      final discardCandidate = await session.uploadQueue.enqueue(
        CaptureSubmission(
          kind: CaptureKind.document,
          title: 'Draft Note',
          fileName: 'draft.pdf',
          mimeType: 'application/pdf',
          bytes: Uint8List.fromList(utf8.encode('draft-bytes-1')),
        ),
      );
      await session.uploadQueue.enqueue(
        CaptureSubmission(
          kind: CaptureKind.document,
          title: 'Second Note',
          fileName: 'second.pdf',
          mimeType: 'application/pdf',
          bytes: Uint8List.fromList(utf8.encode('second-bytes-2')),
        ),
      );
      await tester.pumpAndSettle();
      expect(session.uploadQueue.pendingCount, 2);

      await tester.tap(find.byKey(const Key('pending-uploads-banner')));
      await tester.pumpAndSettle();
      await tester.tap(
        find.byKey(Key('discard-upload-${discardCandidate.item!.id}')),
      );
      await tester.pumpAndSettle();
      expect(session.uploadQueue.pendingCount, 1);

      Navigator.of(tester.element(find.text('Pending Uploads'))).pop();
      await tester.pumpAndSettle();

      // Voluntary signOut wipes all remaining encrypted files on disk.
      await session.signOut();
      await tester.pumpAndSettle();
      expect(session.uploadQueue.pendingCount, 0);
      expect(tempDir.listSync(), isEmpty);
    });
  });
}
