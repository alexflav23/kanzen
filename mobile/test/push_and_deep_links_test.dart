import 'dart:convert';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

import 'package:kanzen_mobile/api/api_client.dart';
import 'package:kanzen_mobile/main.dart';
import 'package:kanzen_mobile/navigation/deep_link_router.dart';
import 'package:kanzen_mobile/notifications/push_notification_manager.dart';
import 'package:kanzen_mobile/security/key_store.dart';
import 'package:kanzen_mobile/state/session.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'support.dart';

void main() {
  group('PushNotificationManager & DeepLinkRouter (#23 AC5)', () {
    test(
        'registers device push token on sign-in, rotates on refresh, and revokes on sign-out',
        () async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final pushEvents = <String>[];
      final fakePush = FakePushTokenProvider(
        platform: 'apns',
        permissionGranted: true,
        currentDeviceToken: 'apns-token-v1',
      );
      addTearDown(fakePush.dispose);

      final client = ApiClient(
        baseUrl: 'http://test',
        httpClient: MockClient((req) async {
          if (req.url.path == '/api/dev/token') {
            return http.Response(
                jsonEncode(<String, String>{'token': 'dev-jwt'}), 200);
          }
          if (req.url.path == '/api/me') {
            return http.Response(jsonEncode(principalMe), 200);
          }
          if (req.method == 'POST' &&
              req.url.path == '/api/notifications/devices') {
            final body = jsonDecode(req.body) as Map<String, dynamic>;
            pushEvents.add(
              'REGISTER:${body['platform']}:${body['token']}:prev=${body['previousToken'] ?? 'none'}:auth=${req.headers['Authorization']}',
            );
            return http.Response(
              jsonEncode(<String, Object?>{
                'id': 'dev-1',
                'platform': body['platform'],
                'token': body['token'],
              }),
              200,
            );
          }
          if (req.method == 'DELETE' &&
              req.url.path.startsWith('/api/notifications/devices/')) {
            final tok = Uri.decodeComponent(
              req.url.path.substring('/api/notifications/devices/'.length),
            );
            pushEvents.add('REVOKE:$tok:auth=${req.headers['Authorization']}');
            return http.Response(jsonEncode(<String, bool>{'ok': true}), 200);
          }
          return http.Response('{}', 404);
        }),
      );

      final session = Session(
        client,
        keyStore: InMemoryKeyStore(),
        pushTokenProvider: fakePush,
      );

      // Sign in → auto-registers apns-token-v1.
      await session.signInDev(kPersonas.first);
      expect(session.pushManager.registeredToken, 'apns-token-v1');
      expect(
        pushEvents,
        <String>['REGISTER:apns:apns-token-v1:prev=none:auth=Bearer dev-jwt'],
      );

      // OS rotates APNs token → registers apns-token-v2 and revokes apns-token-v1.
      await session.pushManager.rotateToken('apns-token-v2');
      expect(session.pushManager.registeredToken, 'apns-token-v2');
      expect(
        pushEvents.sublist(1),
        <String>[
          'REGISTER:apns:apns-token-v2:prev=apns-token-v1:auth=Bearer dev-jwt',
          'REVOKE:apns-token-v1:auth=Bearer dev-jwt',
        ],
      );

      // Sign out → revokes apns-token-v2 while bearer token is still attached!
      await session.signOut();
      expect(session.pushManager.registeredToken, isNull);
      expect(
        pushEvents.last,
        'REVOKE:apns-token-v2:auth=Bearer dev-jwt',
      );
    });

    testWidgets(
        'unauthenticated deep link is stashed, prompts sign-in, and resumes to target after auth',
        (tester) async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final session = mockSession(router: (req) {
        if (req.url.path == '/api/dashboard') {
          return <String, int>{
            'pendingApprovals': 0,
            'properties': 2,
            'assets': 1,
            'expiringPermits': 0,
          };
        }
        if (req.url.path == '/api/assets/a-royal-oak') {
          return <String, Object?>{
            'id': 'a-royal-oak',
            'title': 'Royal Oak Jumbo',
            'maker': 'Audemars Piguet',
            'ownershipStatus': 'owned',
            'acquisitionCostMinor': 6800000,
            'acquisitionCurrency': 'GBP',
          };
        }
        return null;
      });

      final router = DeepLinkRouter(session: session);
      addTearDown(router.dispose);

      await tester.pumpWidget(
        KanzenApp(
          session: session,
          deepLinkRouter: router,
          initialDeepLink:
              Uri.parse('https://app.kanzen.family/assets/a-royal-oak'),
        ),
      );
      await tester.pumpAndSettle();

      // Signed out: link is stashed and LoginScreen prompts sign-in.
      expect(router.pendingUri?.path, '/assets/a-royal-oak');
      expect(
        find.textContaining('Sign in to open /assets/a-royal-oak'),
        findsOneWidget,
      );

      // Complete sign-in → automatically resumes stashed deep link!
      await tester.tap(find.text('Flavian'));
      await tester.pumpAndSettle();

      expect(router.pendingUri, isNull);
      expect(find.text('Royal Oak Jumbo'), findsOneWidget);
      expect(find.text('£68,000'), findsOneWidget);
    });

    testWidgets(
        'enforces RBAC on deep links (staff blocked from /finance and /assets/:id) and handles 404 targets gracefully',
        (tester) async {
      var forbiddenEndpointHit = false;
      final fakePush = FakePushTokenProvider(permissionGranted: false);
      addTearDown(fakePush.dispose);

      final client = ApiClient(
        baseUrl: 'http://test',
        httpClient: MockClient((req) async {
          if (req.url.path == '/api/me') {
            return http.Response(jsonEncode(staffMe), 200);
          }
          if (req.url.path == '/api/dashboard') {
            return http.Response(
              jsonEncode(<String, int>{
                'pendingApprovals': 0,
                'properties': 1,
                'assets': 0,
                'expiringPermits': 0,
              }),
              200,
            );
          }
          if (req.url.path == '/api/expenses' ||
              req.url.path.startsWith('/api/assets/')) {
            forbiddenEndpointHit = true;
            return http.Response('{"code":"forbidden","detail":"nope"}', 403);
          }
          if (req.url.path == '/api/properties/prop-sg') {
            return http.Response(
              jsonEncode(<String, Object?>{
                'id': 'prop-sg',
                'name': 'Nassim Residence',
                'jurisdiction': 'SG',
                'currency': 'SGD',
                'status': 'active',
                'rooms': 6,
                'assets': 0,
                'bills': 0,
                'vendors': 3,
              }),
              200,
            );
          }
          if (req.url.path == '/api/tasks/deleted-task') {
            return http.Response(
              jsonEncode(<String, String>{
                'code': 'not_found',
                'detail': 'Task gone',
              }),
              404,
            );
          }
          if (req.url.path == '/api/agent/actions') {
            return http.Response('[]', 200);
          }
          return http.Response('{"code":"not_found","detail":"x"}', 404);
        }),
      );

      final session = Session(
        client,
        keyStore: InMemoryKeyStore(),
        pushTokenProvider: fakePush,
      );
      final router = DeepLinkRouter(session: session);
      addTearDown(router.dispose);

      SharedPreferences.setMockInitialValues(<String, Object>{
        'kanzen.token': 'staff-jwt',
      });
      await tester.pumpWidget(
        KanzenApp(session: session, deepLinkRouter: router),
      );
      await tester.pumpAndSettle();

      // 1. Staff deep-linking to /finance renders "No access" without hitting /api/expenses.
      await router.openLink('kanzen://finance');
      await tester.pumpAndSettle();
      expect(find.text('No access'), findsOneWidget);
      expect(forbiddenEndpointHit, isFalse);

      // 2. Staff deep-linking to /assets/:id renders "No access" without hitting /api/assets/:id.
      await router.openLink('https://app.kanzen.family/assets/secret-watch');
      await tester.pumpAndSettle();
      expect(find.text('No access'), findsOneWidget);
      expect(forbiddenEndpointHit, isFalse);

      // 3. Authorized property deep link loads property card.
      await router.openLink('kanzen://properties/prop-sg');
      await tester.pumpAndSettle();
      expect(find.text('Nassim Residence'), findsOneWidget);

      // 4. Push notification tap to a resolved/deleted task renders graceful 404 state.
      fakePush.emitNotificationTap(
        Uri.parse('https://app.kanzen.family/tasks/deleted-task'),
      );
      await tester.pumpAndSettle();
      expect(find.text('Task not found'), findsOneWidget);
      expect(
        find.text('This task was already actioned or removed.'),
        findsOneWidget,
      );

      // 5. /capture and /inbox deep links route cleanly.
      await router.openLink('kanzen://capture?kind=document');
      await tester.pumpAndSettle();
      expect(find.text('New Capture'), findsOneWidget);

      await router.openLink('kanzen://inbox');
      await tester.pumpAndSettle();
      expect(find.text('All clear — nothing to triage.'), findsOneWidget);
    });
  });
}
