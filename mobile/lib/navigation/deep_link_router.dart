import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../capture/capture_source.dart';
import '../state/session.dart';

/// Canonical deep-link target kinds supported by Kanzen mobile (Issue #23 AC5).
enum DeepLinkTargetKind {
  inbox,
  assetDetail,
  propertyDetail,
  finance,
  people,
  tasks,
  capture,
  authCallback,
  unknown,
}

enum DeepLinkStatus {
  stashedForAuth,
  authorized,
  forbidden,
  unknownRoute,
}

/// Normalized representation of `kanzen://...` or `https://app.kanzen.family/...`.
class ParsedDeepLink {
  static const Set<String> supportedWebHosts = <String>{
    'app.kanzen.family',
    'kanzen.family',
  };

  final Uri rawUri;
  final DeepLinkTargetKind kind;
  final String normalizedPath;
  final String? entityId;
  final Map<String, String> queryParameters;

  const ParsedDeepLink({
    required this.rawUri,
    required this.kind,
    required this.normalizedPath,
    this.entityId,
    this.queryParameters = const <String, String>{},
  });

  CaptureKind get captureKind => CaptureKind.fromName(queryParameters['kind']);

  /// Parses `kanzen://` custom-scheme URIs and `https://app.kanzen.family/`
  /// universal/app links into canonical routes.
  static ParsedDeepLink? tryParse(Uri uri) {
    final scheme = uri.scheme.toLowerCase();
    String rawPath;
    if (scheme == 'kanzen') {
      // For `kanzen://assets/a1`, Dart's Uri puts `assets` in `host` and `/a1`
      // in `path`. For `kanzen:///assets/a1`, `host` is empty.
      rawPath = uri.host.isNotEmpty ? '/${uri.host}${uri.path}' : uri.path;
    } else if ((scheme == 'https' || scheme == 'http') &&
        supportedWebHosts.contains(uri.host.toLowerCase())) {
      rawPath = uri.path;
    } else {
      return null;
    }

    final segments = rawPath
        .split('/')
        .where((s) => s.isNotEmpty)
        .map(Uri.decodeComponent)
        .toList();
    final normalized = '/${segments.join('/')}';
    final qp = uri.queryParameters;

    if (segments.length == 2 &&
        segments[0] == 'auth' &&
        segments[1] == 'callback') {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.authCallback,
        normalizedPath: normalized,
        queryParameters: qp,
      );
    }

    if (segments.length == 1 &&
        (segments[0] == 'inbox' || segments[0] == 'triage')) {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.inbox,
        normalizedPath: '/inbox',
        queryParameters: qp,
      );
    }

    if (segments.length == 2 && segments[0] == 'assets') {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.assetDetail,
        normalizedPath: normalized,
        entityId: segments[1],
        queryParameters: qp,
      );
    }

    if (segments.length == 2 && segments[0] == 'properties') {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.propertyDetail,
        normalizedPath: normalized,
        entityId: segments[1],
        queryParameters: qp,
      );
    }

    if (segments.length == 1 &&
        (segments[0] == 'finance' || segments[0] == 'money')) {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.finance,
        normalizedPath: '/finance',
        queryParameters: qp,
      );
    }

    if (segments.length == 1 && segments[0] == 'people') {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.people,
        normalizedPath: '/people',
        queryParameters: qp,
      );
    }

    if ((segments.length == 1 || segments.length == 2) &&
        segments[0] == 'tasks') {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.tasks,
        normalizedPath: normalized,
        entityId: segments.length == 2 ? segments[1] : null,
        queryParameters: qp,
      );
    }

    if (segments.length == 1 && segments[0] == 'capture') {
      return ParsedDeepLink(
        rawUri: uri,
        kind: DeepLinkTargetKind.capture,
        normalizedPath: '/capture',
        queryParameters: qp,
      );
    }

    return ParsedDeepLink(
      rawUri: uri,
      kind: DeepLinkTargetKind.unknown,
      normalizedPath: normalized,
      queryParameters: qp,
    );
  }
}

class DeepLinkResolution {
  final ParsedDeepLink link;
  final DeepLinkStatus status;

  const DeepLinkResolution({
    required this.link,
    required this.status,
  });
}

/// Authenticated deep-link router handling `kanzen://` and
/// `https://app.kanzen.family/` links (Issue #23 AC5).
///
/// - When signed out: stashes the pending URI and prompts sign-in, resuming
///   automatically once [Session] reaches [AuthStatus.signedIn].
/// - Enforces RBAC role/permission checks before mounting target screens so
///   unauthorized targets (e.g. `/finance` or `/assets/:id` for `staff`) render
///   a clean "No access" state with zero data leakage.
class DeepLinkRouter extends ChangeNotifier {
  static const MethodChannel defaultChannel =
      MethodChannel('com.kanzen.mobile/deeplink');

  final Session session;
  final MethodChannel _channel;

  Uri? _pendingUri;
  DeepLinkResolution? _activeResolution;
  AuthStatus _lastAuthStatus;

  DeepLinkRouter({
    required this.session,
    MethodChannel? channel,
  })  : _channel = channel ?? defaultChannel,
        _lastAuthStatus = session.status {
    session.addListener(_onSessionChanged);
    _channel.setMethodCallHandler(_onNativeLink);
  }

  Uri? get pendingUri => _pendingUri;
  DeepLinkResolution? get activeResolution => _activeResolution;
  bool get hasPendingAuthRedirect => _pendingUri != null;

  Future<Object?> _onNativeLink(MethodCall call) async {
    if (call.method == 'onDeepLink') {
      final raw = call.arguments as String?;
      if (raw != null && raw.isNotEmpty) {
        await openLink(raw);
      }
    }
    return null;
  }

  /// Queries any launch-time native link once the widget tree is ready.
  Future<void> checkInitialPlatformLink() async {
    try {
      final initial = await _channel.invokeMethod<String>('getInitialLink');
      if (initial != null && initial.isNotEmpty) {
        await openLink(initial);
      }
    } on MissingPluginException {
      // No native deep-link channel registered in headless/sandbox environments.
    } on PlatformException {
      // Ignore malformed launch link.
    }
  }

  Future<DeepLinkResolution?> openLink(String rawUrl) {
    final uri = Uri.tryParse(rawUrl);
    if (uri == null) return Future<DeepLinkResolution?>.value(null);
    return openUri(uri);
  }

  /// Routes [uri], stashing it if unauthenticated or resolving permissions if
  /// signed in.
  Future<DeepLinkResolution?> openUri(Uri uri) async {
    final parsed = ParsedDeepLink.tryParse(uri);
    if (parsed == null) return null;

    if (parsed.kind == DeepLinkTargetKind.authCallback) {
      await session.completeCognitoCallback(uri);
      return DeepLinkResolution(
        link: parsed,
        status: DeepLinkStatus.authorized,
      );
    }

    if (session.status != AuthStatus.signedIn) {
      _pendingUri = uri;
      final res = DeepLinkResolution(
        link: parsed,
        status: DeepLinkStatus.stashedForAuth,
      );
      _activeResolution = res;
      notifyListeners();
      return res;
    }

    return _resolveAuthenticated(parsed);
  }

  DeepLinkResolution _resolveAuthenticated(ParsedDeepLink parsed) {
    _pendingUri = null;
    if (parsed.kind == DeepLinkTargetKind.unknown) {
      final res = DeepLinkResolution(
        link: parsed,
        status: DeepLinkStatus.unknownRoute,
      );
      _activeResolution = res;
      notifyListeners();
      return res;
    }

    final allowed = _isPermitted(parsed, session);
    final res = DeepLinkResolution(
      link: parsed,
      status: allowed ? DeepLinkStatus.authorized : DeepLinkStatus.forbidden,
    );
    _activeResolution = res;
    notifyListeners();
    return res;
  }

  bool _isPermitted(ParsedDeepLink parsed, Session s) {
    final me = s.me;
    if (me == null) return false;

    switch (parsed.kind) {
      case DeepLinkTargetKind.inbox:
        return true;
      case DeepLinkTargetKind.assetDetail:
        return s.can('asset');
      case DeepLinkTargetKind.propertyDetail:
        return s.can('property');
      case DeepLinkTargetKind.finance:
        return s.can('bill') || s.can('expense');
      case DeepLinkTargetKind.people:
        return s.can('person');
      case DeepLinkTargetKind.tasks:
        // Tasks are assignable across Principal/Manager/Staff unless explicitly
        // revoked (`task` -> `none`).
        final explicitNone = me.permissions.any(
          (p) => p.resource == 'task' && p.field == null && p.level == 'none',
        );
        return !explicitNone &&
            (s.can('task') ||
                me.role == 'principal' ||
                me.role == 'manager' ||
                me.role == 'staff');
      case DeepLinkTargetKind.capture:
        final explicitNone = me.permissions.any(
          (p) =>
              p.resource == 'document' && p.field == null && p.level == 'none',
        );
        return !explicitNone;
      case DeepLinkTargetKind.authCallback:
        return true;
      case DeepLinkTargetKind.unknown:
        return false;
    }
  }

  /// Dismisses an active detail/forbidden/not-found deep-link overlay and
  /// returns to the main tab shell.
  void clearActiveResolution() {
    if (_activeResolution == null) return;
    _activeResolution = null;
    notifyListeners();
  }

  void _onSessionChanged() {
    final current = session.status;
    if (_lastAuthStatus != AuthStatus.signedIn &&
        current == AuthStatus.signedIn &&
        _pendingUri != null) {
      final stashed = _pendingUri!;
      _pendingUri = null;
      final parsed = ParsedDeepLink.tryParse(stashed);
      if (parsed != null) {
        _resolveAuthenticated(parsed);
      }
    } else if (_lastAuthStatus == AuthStatus.signedIn &&
        current == AuthStatus.signedOut) {
      // Wipe active deep-link resolution on sign-out/revocation so no sensitive
      // route state persists across identities.
      _activeResolution = null;
      notifyListeners();
    }
    _lastAuthStatus = current;
  }

  @override
  void dispose() {
    session.removeListener(_onSessionChanged);
    super.dispose();
  }
}
