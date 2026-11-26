import 'package:flutter/material.dart';

import 'api/api_client.dart';
import 'navigation/deep_link_router.dart';
import 'screens/capture.dart';
import 'screens/dashboard.dart';
import 'screens/deep_link_views.dart';
import 'screens/finance.dart';
import 'screens/inventory.dart';
import 'screens/login.dart';
import 'screens/people.dart';
import 'screens/properties.dart';
import 'screens/triage.dart';
import 'state/session.dart';
import 'theme.dart';
import 'widgets/pending_uploads_banner.dart';

/// Backend base URL. Defaults to the local docker stack (the non-standard +20000
/// host port); override at build time with `--dart-define=API_BASE=...`
/// (e.g. `http://10.0.2.2:28080` on the Android emulator, or the prod ALB host).
const apiBaseUrl =
    String.fromEnvironment('API_BASE', defaultValue: 'http://localhost:28080');

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(KanzenApp(session: Session(ApiClient(baseUrl: apiBaseUrl))));
}

/// F31 — Kanzen companion. A real client against the same `/api` as the web app:
/// Cognito PKCE + Demo Mode auth, `/api/me` RBAC, encrypted offline capture
/// queue, push token lifecycle, and authenticated deep links.
class KanzenApp extends StatefulWidget {
  final Session session;
  final DeepLinkRouter? deepLinkRouter;
  final Uri? initialDeepLink;
  final int initialTab;

  KanzenApp({
    super.key,
    required this.session,
    this.deepLinkRouter,
    this.initialDeepLink,
  }) : initialTab = int.tryParse(Uri.base.queryParameters['tab'] ?? '') ?? 0;

  @override
  State<KanzenApp> createState() => _KanzenAppState();
}

class _KanzenAppState extends State<KanzenApp> with WidgetsBindingObserver {
  late final DeepLinkRouter _router;
  late final bool _ownsRouter;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _ownsRouter = widget.deepLinkRouter == null;
    _router = widget.deepLinkRouter ?? DeepLinkRouter(session: widget.session);
    widget.session.onPushDeepLink = (uri) async {
      await _router.openUri(uri);
    };

    if (widget.initialDeepLink != null) {
      _router.openUri(widget.initialDeepLink!);
    }
    if (widget.session.status == AuthStatus.loading) {
      widget.session.bootstrap();
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed &&
        widget.session.status == AuthStatus.signedIn) {
      widget.session.ensureFreshToken();
      if (widget.session.uploadQueue.hasPending) {
        widget.session.uploadQueue.processDue();
      }
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    if (_ownsRouter) {
      _router.dispose();
    }
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return SessionScope(
      session: widget.session,
      child: MaterialApp(
        title: 'Kanzen',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(
          useMaterial3: true,
          scaffoldBackgroundColor: K.bg,
          colorScheme: ColorScheme.fromSeed(seedColor: K.accent),
          navigationBarTheme:
              const NavigationBarThemeData(backgroundColor: K.bgElev),
        ),
        home: ListenableBuilder(
          listenable: Listenable.merge(<Listenable>[widget.session, _router]),
          builder: (context, _) {
            switch (widget.session.status) {
              case AuthStatus.loading:
                return const _Splash();
              case AuthStatus.signedOut:
                return LoginScreen(
                  widget.session,
                  deepLinkRouter: _router,
                );
              case AuthStatus.signedIn:
                return HomeShell(
                  initialTab: widget.initialTab,
                  deepLinkRouter: _router,
                );
            }
          },
        ),
      ),
    );
  }
}

class _Splash extends StatelessWidget {
  const _Splash();
  @override
  Widget build(BuildContext context) => const Scaffold(
        backgroundColor: KSig.bg,
        body: Center(child: CircularProgressIndicator(color: KSig.gold)),
      );
}

/// One bottom-nav entry: its destination chrome, the screen, and the permission
/// that must be held to even see the tab (server still enforces every read).
class _Tab {
  final String label;
  final IconData icon;
  final IconData? selectedIcon;
  final Widget screen;
  final bool Function(Session)? gate;
  const _Tab(this.label, this.icon, this.screen,
      {this.selectedIcon, this.gate});
}

class HomeShell extends StatefulWidget {
  final int initialTab;
  final DeepLinkRouter? deepLinkRouter;

  const HomeShell({
    super.key,
    this.initialTab = 0,
    this.deepLinkRouter,
  });

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> {
  late int _index = widget.initialTab;

  // The full tab set, in order. Inventory (assets) and Money (finance) are
  // Principal/Manager surfaces — Staff like Marcia/Siti never see them (AC1/AC7),
  // matching how the web nav recalibrates via can().
  static const _allTabs = <_Tab>[
    _Tab('Home', Icons.home_outlined, DashboardScreen(),
        selectedIcon: Icons.home),
    _Tab('Inventory', Icons.inventory_2_outlined, InventoryScreen(),
        gate: _canAssets),
    _Tab('Properties', Icons.home_work_outlined, PropertiesScreen()),
    _Tab('People', Icons.people_outline, PeopleScreen()),
    _Tab('Money', Icons.account_balance_wallet_outlined, FinanceScreen(),
        gate: _canFinance),
    _Tab('Triage', Icons.inbox_outlined, TriageScreen(),
        selectedIcon: Icons.inbox),
  ];

  static bool _canAssets(Session s) => s.can('asset');
  static bool _canFinance(Session s) => s.can('bill') || s.can('expense');

  @override
  void initState() {
    super.initState();
    widget.deepLinkRouter?.addListener(_syncTabWithDeepLink);
    WidgetsBinding.instance.addPostFrameCallback((_) => _syncTabWithDeepLink());
  }

  @override
  void didUpdateWidget(covariant HomeShell oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.deepLinkRouter != widget.deepLinkRouter) {
      oldWidget.deepLinkRouter?.removeListener(_syncTabWithDeepLink);
      widget.deepLinkRouter?.addListener(_syncTabWithDeepLink);
      _syncTabWithDeepLink();
    }
  }

  @override
  void dispose() {
    widget.deepLinkRouter?.removeListener(_syncTabWithDeepLink);
    super.dispose();
  }

  void _syncTabWithDeepLink() {
    if (!mounted) return;
    final router = widget.deepLinkRouter;
    final res = router?.activeResolution;
    if (res == null || res.status != DeepLinkStatus.authorized) return;

    final s = SessionScope.of(context);
    final tabs = _allTabs.where((t) => t.gate == null || t.gate!(s)).toList();

    final String? targetLabel = switch (res.link.kind) {
      DeepLinkTargetKind.inbox => 'Triage',
      DeepLinkTargetKind.finance => 'Money',
      DeepLinkTargetKind.people => 'People',
      _ => null,
    };

    if (targetLabel != null) {
      final found = tabs.indexWhere((t) => t.label == targetLabel);
      if (found != -1) {
        setState(() => _index = found);
        router!.clearActiveResolution();
      }
    }
  }

  Widget? _buildDeepLinkOverlay(DeepLinkRouter? router) {
    final res = router?.activeResolution;
    if (res == null) return null;
    void dismiss() => router!.clearActiveResolution();

    if (res.status == DeepLinkStatus.forbidden) {
      return DeepLinkForbiddenScreen(
        targetPath: res.link.normalizedPath,
        onBack: dismiss,
      );
    }
    if (res.status == DeepLinkStatus.unknownRoute) {
      return DeepLinkNotFoundScreen(
        title: 'Page not found',
        detail: 'No screen matches ${res.link.normalizedPath}.',
        onBack: dismiss,
      );
    }
    if (res.status != DeepLinkStatus.authorized) return null;

    switch (res.link.kind) {
      case DeepLinkTargetKind.assetDetail:
        return AssetDeepLinkScreen(
          assetId: res.link.entityId ?? '',
          onBack: dismiss,
        );
      case DeepLinkTargetKind.propertyDetail:
        return PropertyDeepLinkScreen(
          propertyId: res.link.entityId ?? '',
          onBack: dismiss,
        );
      case DeepLinkTargetKind.tasks:
        return TasksDeepLinkScreen(
          taskId: res.link.entityId,
          onBack: dismiss,
        );
      case DeepLinkTargetKind.capture:
        return Scaffold(
          backgroundColor: K.bg,
          appBar: AppBar(
            backgroundColor: K.bg,
            leading: IconButton(
              icon: const Icon(Icons.arrow_back),
              onPressed: dismiss,
            ),
            title: const Text('New Capture'),
          ),
          body: CaptureScreen(
            embedded: true,
            initialKind: res.link.captureKind,
            initialTargetType: res.link.queryParameters['targetType'],
            initialTargetId: res.link.queryParameters['targetId'],
          ),
        );
      case DeepLinkTargetKind.inbox:
      case DeepLinkTargetKind.finance:
      case DeepLinkTargetKind.people:
      case DeepLinkTargetKind.authCallback:
      case DeepLinkTargetKind.unknown:
        return null;
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = SessionScope.of(context);
    final tabs = _allTabs.where((t) => t.gate == null || t.gate!(s)).toList();
    final index = _index.clamp(0, tabs.length - 1);
    final overlay = _buildDeepLinkOverlay(widget.deepLinkRouter);

    return Scaffold(
      backgroundColor: K.bg,
      body: Column(
        children: [
          PendingUploadsBanner(queue: s.uploadQueue),
          Expanded(
            child: overlay ??
                IndexedStack(
                  index: index,
                  children: [for (final t in tabs) t.screen],
                ),
          ),
        ],
      ),
      bottomNavigationBar: NavigationBar(
        selectedIndex: index,
        onDestinationSelected: (i) {
          widget.deepLinkRouter?.clearActiveResolution();
          setState(() => _index = i);
        },
        destinations: [
          for (final t in tabs)
            NavigationDestination(
              icon: Icon(t.icon),
              selectedIcon: Icon(t.selectedIcon ?? t.icon),
              label: t.label,
            ),
        ],
      ),
    );
  }
}
