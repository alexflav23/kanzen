import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:kanzen_mobile/api/api_client.dart';
import 'package:kanzen_mobile/auth/cognito_pkce_auth.dart';
import 'package:kanzen_mobile/capture/capture_source.dart';
import 'package:kanzen_mobile/capture/encrypted_upload_queue.dart';
import 'package:kanzen_mobile/security/key_store.dart';
import 'package:kanzen_mobile/state/session.dart';
import 'package:kanzen_mobile/theme.dart';
import 'support.dart';

class _FakeBrowserLauncher implements AuthBrowserLauncher {
  final Future<Uri?> Function(Uri authorizeUri, String scheme) handler;
  _FakeBrowserLauncher(this.handler);

  @override
  Future<Uri?> launchAuthSession({
    required Uri authorizeUri,
    required String callbackScheme,
  }) =>
      handler(authorizeUri, callbackScheme);
}

void main() {
  group('CognitoPkceAuth — PKCE S256 & OAuth2 lifecycle (#11)', () {
    test('computes RFC 7636 Appendix B S256 code_challenge and valid verifiers',
        () {
      // Official RFC 7636 Appendix B test vector:
      const rfcVerifier = 'dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk';
      const rfcExpectedChallenge =
          'E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM';

      expect(
        CognitoPkceAuth.computeCodeChallengeS256(rfcVerifier),
        rfcExpectedChallenge,
      );

      final auth = CognitoPkceAuth(
        config: const CognitoConfig(
          domain: 'https://auth.kanzen.family',
          clientId: 'mobile-client-1',
          redirectUri: 'kanzen://auth/callback',
        ),
      );
      final challenge = auth.createPkceChallenge();
      expect(challenge.codeVerifier.length, greaterThanOrEqualTo(43));
      expect(challenge.codeVerifier.contains('='), isFalse);
      expect(challenge.codeChallenge.contains('='), isFalse);
      expect(challenge.method, 'S256');

      final uri = auth.buildAuthorizeUri(challenge);
      expect(uri.origin, 'https://auth.kanzen.family');
      expect(uri.path, '/oauth2/authorize');
      expect(uri.queryParameters['response_type'], 'code');
      expect(uri.queryParameters['client_id'], 'mobile-client-1');
      expect(uri.queryParameters['redirect_uri'], 'kanzen://auth/callback');
      expect(uri.queryParameters['code_challenge'], challenge.codeChallenge);
      expect(uri.queryParameters['code_challenge_method'], 'S256');
      expect(uri.queryParameters['state'], challenge.state);
    });

    test(
        'exchanges authorization code for tokens, validates state, and rotates refresh tokens',
        () async {
      final now = DateTime.utc(2026, 9, 1, 12, 0);
      final idJwt1 = JwtInspector.buildUnsignedJwt(<String, Object?>{
        'sub': 'u-toby',
        'email': 'toby@kanzen.family',
        'exp':
            now.add(const Duration(minutes: 60)).millisecondsSinceEpoch ~/ 1000,
      });
      final idJwt2 = JwtInspector.buildUnsignedJwt(<String, Object?>{
        'sub': 'u-toby',
        'email': 'toby@kanzen.family',
        'exp': now.add(const Duration(minutes: 120)).millisecondsSinceEpoch ~/
            1000,
      });

      String? capturedGrantType;
      String? capturedVerifier;
      String? capturedRefresh;

      final oauthHttp = MockClient((req) async {
        expect(req.url.toString(), 'https://auth.kanzen.family/oauth2/token');
        expect(
          req.headers['Content-Type'],
          contains('application/x-www-form-urlencoded'),
        );
        final form = Uri.splitQueryString(req.body);
        capturedGrantType = form['grant_type'];
        if (form['grant_type'] == 'authorization_code') {
          capturedVerifier = form['code_verifier'];
          return http.Response(
            jsonEncode(<String, Object?>{
              'id_token': idJwt1,
              'access_token': 'acc-1',
              'refresh_token': 'rt-initial',
              'expires_in': 3600,
              'token_type': 'Bearer',
            }),
            200,
          );
        }
        if (form['grant_type'] == 'refresh_token') {
          capturedRefresh = form['refresh_token'];
          return http.Response(
            jsonEncode(<String, Object?>{
              'id_token': idJwt2,
              'access_token': 'acc-2',
              'refresh_token': 'rt-rotated-2',
              'expires_in': 3600,
              'token_type': 'Bearer',
            }),
            200,
          );
        }
        return http.Response('{"error":"unsupported_grant_type"}', 400);
      });

      late String issuedVerifier;
      final auth = CognitoPkceAuth(
        config: const CognitoConfig(
          domain: 'https://auth.kanzen.family/',
          clientId: 'kanzen-ios',
        ),
        httpClient: oauthHttp,
        clock: () => now,
        browserLauncher: _FakeBrowserLauncher((authorizeUri, scheme) async {
          expect(scheme, 'kanzen');
          final state = authorizeUri.queryParameters['state']!;
          return Uri.parse(
              'kanzen://auth/callback?code=auth-code-99&state=$state');
        }),
      );

      final tokens = await auth.authorizeAndExchange();
      expect(tokens, isNotNull);
      expect(capturedGrantType, 'authorization_code');
      issuedVerifier = capturedVerifier!;
      expect(issuedVerifier.length, greaterThanOrEqualTo(43));
      expect(tokens!.bearerToken, idJwt1);
      expect(tokens.refreshToken, 'rt-initial');

      // State mismatch is rejected as a CSRF guard.
      expect(
        () => auth.exchangeCodeForTokens(
          code: 'auth-code-99',
          codeVerifier: issuedVerifier,
          expectedState: 'expected-1',
          returnedState: 'tampered-2',
        ),
        throwsA(isA<AuthException>()),
      );

      // Refresh-token rotation updates both id_token and rotated refresh_token.
      final refreshed = await auth.refreshTokens(tokens.refreshToken!);
      expect(capturedRefresh, 'rt-initial');
      expect(refreshed.bearerToken, idJwt2);
      expect(refreshed.refreshToken, 'rt-rotated-2');
    });

    test(
        'Session proactively refreshes an expiring JWT before API requests and wipes state on 401/revocation',
        () async {
      SharedPreferences.setMockInitialValues(<String, Object>{});
      final tempDir =
          await Directory.systemTemp.createTemp('kanzen_auth_wipe_test_');
      addTearDown(() async {
        if (await tempDir.exists()) await tempDir.delete(recursive: true);
      });

      var currentNow = DateTime.utc(2026, 9, 1, 12, 0);
      final shortLivedJwt = JwtInspector.buildUnsignedJwt(<String, Object?>{
        'sub': 'u-toby',
        'exp':
            currentNow.add(const Duration(minutes: 5)).millisecondsSinceEpoch ~/
                1000,
      });
      final freshJwt = JwtInspector.buildUnsignedJwt(<String, Object?>{
        'sub': 'u-toby',
        'exp':
            currentNow.add(const Duration(hours: 1)).millisecondsSinceEpoch ~/
                1000,
      });

      var refreshCalls = 0;
      var revokeNextRefresh = false;

      final cognito = CognitoPkceAuth(
        config: const CognitoConfig(
          domain: 'https://auth.kanzen.family',
          clientId: 'kanzen-ios',
        ),
        clock: () => currentNow,
        httpClient: MockClient((req) async {
          refreshCalls++;
          if (revokeNextRefresh) {
            return http.Response(
              jsonEncode(<String, String>{
                'error': 'invalid_grant',
                'error_description': 'Refresh token revoked',
              }),
              400,
            );
          }
          return http.Response(
            jsonEncode(<String, Object?>{
              'id_token': freshJwt,
              'access_token': 'acc-fresh',
              'refresh_token': 'rt-2',
              'expires_in': 3600,
            }),
            200,
          );
        }),
        browserLauncher: _FakeBrowserLauncher((uri, _) async {
          return Uri.parse(
            'kanzen://auth/callback?code=c1&state=${uri.queryParameters['state']}',
          );
        }),
      );

      final seenAuthHeaders = <String?>[];
      var forceBackend401 = false;
      final apiClient = ApiClient(
        baseUrl: 'http://test',
        httpClient: MockClient((req) async {
          seenAuthHeaders.add(req.headers['Authorization']);
          if (forceBackend401) {
            return http.Response(
              jsonEncode(<String, String>{
                'code': 'unauthorized',
                'detail': 'Token revoked',
              }),
              401,
            );
          }
          if (req.url.path == '/api/me') {
            return http.Response(jsonEncode(principalMe), 200);
          }
          if (req.url.path == '/api/dashboard') {
            return http.Response(
              jsonEncode(<String, int>{
                'pendingApprovals': 1,
                'properties': 2,
                'assets': 10,
                'expiringPermits': 0,
              }),
              200,
            );
          }
          return http.Response('{"code":"not_found","detail":"x"}', 404);
        }),
      );

      final keyStore = InMemoryKeyStore();
      final session = Session(
        apiClient,
        keyStore: keyStore,
        cognitoAuth: cognito,
        uploadQueueDirectory: tempDir,
        clock: () => currentNow,
        refreshLeeway: const Duration(seconds: 60),
      );

      await session.applyCognitoTokens(
        CognitoTokenSet(
          idToken: shortLivedJwt,
          accessToken: 'acc-initial',
          refreshToken: 'rt-1',
          expiresAt: currentNow.add(const Duration(minutes: 5)),
        ),
      );
      expect(session.status, AuthStatus.signedIn);
      expect(seenAuthHeaders.last, 'Bearer $shortLivedJwt');

      // Queue an encrypted capture while authenticated so we can verify wipe on 401.
      await session.uploadQueue.enqueue(
        CaptureSubmission(
          kind: CaptureKind.document,
          title: 'Sensitive Deed',
          fileName: 'wardian-deed.pdf',
          mimeType: 'application/pdf',
          bytes: Uint8List.fromList(utf8.encode('private-deed-bytes')),
        ),
      );
      expect(session.uploadQueue.pendingCount, 1);
      expect(tempDir.listSync(), isNotEmpty);

      // Advance clock to 30s before JWT expiry → within 60s leeway → proactive refresh!
      currentNow = currentNow.add(const Duration(minutes: 4, seconds: 30));
      await session.api.dashboard();
      expect(refreshCalls, 1);
      expect(seenAuthHeaders.last, 'Bearer $freshJwt');
      expect(session.tokenSet?.refreshToken, 'rt-2');

      // Now simulate token revocation + backend 401 → auto sign-out + full local wipe!
      revokeNextRefresh = true;
      forceBackend401 = true;
      await expectLater(
        session.api.dashboard(),
        throwsA(isA<ApiException>()),
      );

      expect(session.status, AuthStatus.signedOut);
      expect(session.me, isNull);
      expect(apiClient.token, isNull);
      expect(session.uploadQueue.pendingCount, 0);
      expect(tempDir.listSync(), isEmpty);
      expect(keyStore.hasMasterKey(), isFalse);
    });

    testWidgets(
        'LoginScreen renders signature obsidian & champagne-gold palette with Cognito primary and Demo Mode separated',
        (tester) async {
      var cognitoTapped = false;
      final now = DateTime.utc(2026, 9, 1, 12, 0);
      final idJwt = JwtInspector.buildUnsignedJwt(<String, Object?>{
        'sub': 'u-toby',
        'exp': now.add(const Duration(hours: 1)).millisecondsSinceEpoch ~/ 1000,
      });

      final cognito = CognitoPkceAuth(
        config: const CognitoConfig(
          domain: 'https://auth.kanzen.family',
          clientId: 'kanzen-ios',
        ),
        httpClient: MockClient((_) async => http.Response(
              jsonEncode(<String, Object?>{
                'id_token': idJwt,
                'access_token': 'acc',
                'refresh_token': 'rt',
                'expires_in': 3600,
              }),
              200,
            )),
        browserLauncher: _FakeBrowserLauncher((uri, _) async {
          cognitoTapped = true;
          return Uri.parse(
            'kanzen://auth/callback?code=ok&state=${uri.queryParameters['state']}',
          );
        }),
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
                'properties': 2,
                'assets': 5,
                'expiringPermits': 0,
              }),
              200,
            );
          }
          return http.Response('{}', 200);
        }),
      );
      final session = Session(
        client,
        cognitoAuth: cognito,
        keyStore: InMemoryKeyStore(),
      );

      await pumpApp(tester, session, token: null);

      final scaffold = tester.widget<Scaffold>(
        find.byKey(const Key('kanzen-login-screen')),
      );
      expect(scaffold.backgroundColor, const Color(0xFF08080A));
      expect(KSig.bgElev, const Color(0xFF131210));
      expect(KSig.gold, const Color(0xFFDFB96B));
      expect(KSig.ink, const Color(0xFFF6F1E7));

      expect(find.text('Sign in with Cognito'), findsOneWidget);
      expect(find.text('DEMO MODE · LOCAL SANDBOX'), findsOneWidget);

      await tester.tap(find.byKey(const Key('cognito-sign-in-button')));
      await tester.pumpAndSettle();

      expect(cognitoTapped, isTrue);
      expect(session.status, AuthStatus.signedIn);
      expect(session.authMode, AuthMode.cognito);
      expect(find.text('Good morning.'), findsOneWidget);
    });
  });
}
