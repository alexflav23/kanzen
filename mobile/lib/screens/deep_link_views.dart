import 'package:flutter/material.dart';

import '../api/api_client.dart';
import '../api/models.dart';
import '../capture/capture_source.dart';
import '../screens/capture.dart';
import '../state/session.dart';
import '../theme.dart';
import '../widgets/pill.dart';

/// Calm forbidden screen rendered when an authenticated user opens a deep link
/// outside their role/permission scope (e.g. `/finance` for `staff`).
class DeepLinkForbiddenScreen extends StatelessWidget {
  final String targetPath;
  final VoidCallback onBack;

  const DeepLinkForbiddenScreen({
    super.key,
    required this.targetPath,
    required this.onBack,
  });

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: K.bg,
      body: SafeArea(
        child: Center(
          child: Padding(
            padding: const EdgeInsets.all(28),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Icon(Icons.lock_outline, size: 42, color: K.ink3),
                const SizedBox(height: 12),
                const Text(
                  'No access',
                  style: TextStyle(
                    fontSize: 20,
                    fontWeight: FontWeight.w600,
                    color: K.ink,
                  ),
                ),
                const SizedBox(height: 6),
                const Text(
                  "You don't have permission to view this here.",
                  textAlign: TextAlign.center,
                  style: TextStyle(color: K.ink3, fontSize: 13.5),
                ),
                const SizedBox(height: 18),
                FilledButton(
                  onPressed: onBack,
                  style: FilledButton.styleFrom(
                    backgroundColor: K.accent,
                    foregroundColor: K.accentInk,
                  ),
                  child: const Text('Back to Home'),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// Calm missing-resource screen rendered when a deep-linked route or entity has
/// been deleted, resolved, or does not exist (404).
class DeepLinkNotFoundScreen extends StatelessWidget {
  final String title;
  final String detail;
  final VoidCallback onBack;

  const DeepLinkNotFoundScreen({
    super.key,
    this.title = 'Not found',
    this.detail = 'This item is no longer available or has been removed.',
    required this.onBack,
  });

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: K.bg,
      body: SafeArea(
        child: Center(
          child: Padding(
            padding: const EdgeInsets.all(28),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Icon(Icons.search_off_outlined, size: 42, color: K.ink3),
                const SizedBox(height: 12),
                Text(
                  title,
                  style: const TextStyle(
                    fontSize: 20,
                    fontWeight: FontWeight.w600,
                    color: K.ink,
                  ),
                ),
                const SizedBox(height: 6),
                Text(
                  detail,
                  textAlign: TextAlign.center,
                  style: const TextStyle(color: K.ink3, fontSize: 13.5),
                ),
                const SizedBox(height: 18),
                FilledButton(
                  onPressed: onBack,
                  style: FilledButton.styleFrom(
                    backgroundColor: K.accent,
                    foregroundColor: K.accentInk,
                  ),
                  child: const Text('Back to Home'),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// Deep-link target view for `/assets/:id`.
class AssetDeepLinkScreen extends StatefulWidget {
  final String assetId;
  final VoidCallback onBack;

  const AssetDeepLinkScreen({
    super.key,
    required this.assetId,
    required this.onBack,
  });

  @override
  State<AssetDeepLinkScreen> createState() => _AssetDeepLinkScreenState();
}

class _AssetDeepLinkScreenState extends State<AssetDeepLinkScreen> {
  Future<Asset>? _future;

  Future<Asset> _load() => SessionScope.of(context).api.asset(widget.assetId);

  @override
  void didUpdateWidget(covariant AssetDeepLinkScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.assetId != widget.assetId) {
      _future = _load();
    }
  }

  @override
  Widget build(BuildContext context) {
    _future ??= _load();
    return FutureBuilder<Asset>(
      future: _future,
      builder: (context, snap) {
        if (snap.connectionState != ConnectionState.done) {
          return const Scaffold(
            backgroundColor: K.bg,
            body: Center(child: CircularProgressIndicator(color: K.accent)),
          );
        }
        if (snap.hasError) {
          final e = snap.error;
          if (e is ApiException && e.forbidden) {
            return DeepLinkForbiddenScreen(
              targetPath: '/assets/${widget.assetId}',
              onBack: widget.onBack,
            );
          }
          if (e is ApiException && e.notFound) {
            return DeepLinkNotFoundScreen(
              title: 'Asset not found',
              detail: 'This asset has been removed or is outside your scope.',
              onBack: widget.onBack,
            );
          }
          return DeepLinkNotFoundScreen(
            title: 'Could not load asset',
            detail: e is ApiException ? e.detail : 'Something went wrong.',
            onBack: widget.onBack,
          );
        }

        final asset = snap.data!;
        final cost = asset.acquisitionCostMinor == null
            ? '—'
            : money(
                asset.acquisitionCostMinor!,
                asset.acquisitionCurrency ?? 'GBP',
              );

        return Scaffold(
          backgroundColor: K.bg,
          appBar: AppBar(
            backgroundColor: K.bg,
            leading: IconButton(
              icon: const Icon(Icons.arrow_back),
              onPressed: widget.onBack,
            ),
            title: const Text('Asset'),
            actions: [
              IconButton(
                tooltip: 'Add Asset Photo',
                icon: const Icon(Icons.add_a_photo_outlined),
                onPressed: () {
                  Navigator.of(context).push<void>(
                    MaterialPageRoute<void>(
                      builder: (_) => CaptureScreen(
                        initialKind: CaptureKind.assetPhoto,
                        initialTargetType: 'asset',
                        initialTargetId: asset.id,
                      ),
                    ),
                  );
                },
              ),
            ],
          ),
          body: SafeArea(
            child: Padding(
              padding: const EdgeInsets.all(20),
              child: Container(
                padding: const EdgeInsets.all(20),
                decoration: K.card,
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Pill(asset.ownershipStatus, tone: PillTone.accent),
                    const SizedBox(height: 10),
                    if ((asset.maker ?? '').isNotEmpty)
                      Text(
                        asset.maker!,
                        style: const TextStyle(color: K.ink3, fontSize: 13),
                      ),
                    Text(
                      asset.title,
                      style: const TextStyle(
                        fontSize: 22,
                        fontWeight: FontWeight.w600,
                        color: K.ink,
                      ),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      cost,
                      style: const TextStyle(
                        fontSize: 17,
                        fontWeight: FontWeight.w600,
                        color: K.ink2,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}

/// Deep-link target view for `/properties/:id`.
class PropertyDeepLinkScreen extends StatefulWidget {
  final String propertyId;
  final VoidCallback onBack;

  const PropertyDeepLinkScreen({
    super.key,
    required this.propertyId,
    required this.onBack,
  });

  @override
  State<PropertyDeepLinkScreen> createState() => _PropertyDeepLinkScreenState();
}

class _PropertyDeepLinkScreenState extends State<PropertyDeepLinkScreen> {
  Future<Property>? _future;

  Future<Property> _load() =>
      SessionScope.of(context).api.property(widget.propertyId);

  @override
  void didUpdateWidget(covariant PropertyDeepLinkScreen oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.propertyId != widget.propertyId) {
      _future = _load();
    }
  }

  @override
  Widget build(BuildContext context) {
    _future ??= _load();
    return FutureBuilder<Property>(
      future: _future,
      builder: (context, snap) {
        if (snap.connectionState != ConnectionState.done) {
          return const Scaffold(
            backgroundColor: K.bg,
            body: Center(child: CircularProgressIndicator(color: K.accent)),
          );
        }
        if (snap.hasError) {
          final e = snap.error;
          if (e is ApiException && e.forbidden) {
            return DeepLinkForbiddenScreen(
              targetPath: '/properties/${widget.propertyId}',
              onBack: widget.onBack,
            );
          }
          if (e is ApiException && e.notFound) {
            return DeepLinkNotFoundScreen(
              title: 'Property not found',
              detail:
                  'This property has been removed or is outside your scope.',
              onBack: widget.onBack,
            );
          }
          return DeepLinkNotFoundScreen(
            title: 'Could not load property',
            detail: e is ApiException ? e.detail : 'Something went wrong.',
            onBack: widget.onBack,
          );
        }

        final prop = snap.data!;
        return Scaffold(
          backgroundColor: K.bg,
          appBar: AppBar(
            backgroundColor: K.bg,
            leading: IconButton(
              icon: const Icon(Icons.arrow_back),
              onPressed: widget.onBack,
            ),
            title: const Text('Property'),
          ),
          body: SafeArea(
            child: Padding(
              padding: const EdgeInsets.all(20),
              child: Container(
                padding: const EdgeInsets.all(20),
                decoration: K.card,
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    if ((prop.jurisdiction ?? '').isNotEmpty)
                      Pill(prop.jurisdiction!, tone: PillTone.accent),
                    const SizedBox(height: 10),
                    Text(
                      prop.name,
                      style: const TextStyle(
                        fontSize: 22,
                        fontWeight: FontWeight.w600,
                        color: K.ink,
                      ),
                    ),
                    const SizedBox(height: 12),
                    Text(
                      '${prop.rooms} rooms · ${prop.assets} assets · ${prop.vendors} vendors',
                      style: const TextStyle(color: K.ink3, fontSize: 13.5),
                    ),
                  ],
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}

/// Deep-link target view for `/tasks` and `/tasks/:id`.
class TasksDeepLinkScreen extends StatefulWidget {
  final String? taskId;
  final VoidCallback onBack;

  const TasksDeepLinkScreen({
    super.key,
    this.taskId,
    required this.onBack,
  });

  @override
  State<TasksDeepLinkScreen> createState() => _TasksDeepLinkScreenState();
}

class _TasksDeepLinkScreenState extends State<TasksDeepLinkScreen> {
  Future<List<TaskItem>>? _future;

  Future<List<TaskItem>> _load() async {
    final api = SessionScope.of(context).api;
    if (widget.taskId != null && widget.taskId!.isNotEmpty) {
      final item = await api.task(widget.taskId!);
      return <TaskItem>[item];
    }
    return api.tasks();
  }

  @override
  Widget build(BuildContext context) {
    _future ??= _load();
    return FutureBuilder<List<TaskItem>>(
      future: _future,
      builder: (context, snap) {
        if (snap.connectionState != ConnectionState.done) {
          return const Scaffold(
            backgroundColor: K.bg,
            body: Center(child: CircularProgressIndicator(color: K.accent)),
          );
        }
        if (snap.hasError) {
          final e = snap.error;
          if (e is ApiException && e.forbidden) {
            return DeepLinkForbiddenScreen(
              targetPath: '/tasks',
              onBack: widget.onBack,
            );
          }
          if (e is ApiException && e.notFound) {
            return DeepLinkNotFoundScreen(
              title: 'Task not found',
              detail: 'This task was already actioned or removed.',
              onBack: widget.onBack,
            );
          }
          return DeepLinkNotFoundScreen(
            title: 'Could not load tasks',
            detail: e is ApiException ? e.detail : 'Something went wrong.',
            onBack: widget.onBack,
          );
        }

        final tasks = snap.data!;
        return Scaffold(
          backgroundColor: K.bg,
          appBar: AppBar(
            backgroundColor: K.bg,
            leading: IconButton(
              icon: const Icon(Icons.arrow_back),
              onPressed: widget.onBack,
            ),
            title: const Text('Tasks'),
          ),
          body: SafeArea(
            child: ListView(
              padding: const EdgeInsets.all(20),
              children: [
                if (tasks.isEmpty)
                  Container(
                    padding: const EdgeInsets.all(20),
                    decoration: K.card,
                    child: const Text(
                      'No open tasks.',
                      style: TextStyle(color: K.ink3),
                    ),
                  )
                else
                  for (final t in tasks)
                    Container(
                      margin: const EdgeInsets.only(bottom: 10),
                      padding: const EdgeInsets.all(16),
                      decoration: K.card,
                      child: Row(
                        children: [
                          Expanded(
                            child: Text(
                              t.title,
                              style: const TextStyle(
                                fontWeight: FontWeight.w600,
                                color: K.ink,
                              ),
                            ),
                          ),
                          Pill(t.status, tone: PillTone.accent),
                        ],
                      ),
                    ),
              ],
            ),
          ),
        );
      },
    );
  }
}
