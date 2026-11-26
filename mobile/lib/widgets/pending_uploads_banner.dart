import 'package:flutter/material.dart';

import '../capture/encrypted_upload_queue.dart';
import '../theme.dart';
import 'pill.dart';

/// Visible banner surfaced in [HomeShell] whenever [EncryptedUploadQueue] holds
/// pending, retrying, or permanently failed captures (Issue #23 AC3).
class PendingUploadsBanner extends StatelessWidget {
  final EncryptedUploadQueue queue;
  const PendingUploadsBanner({super.key, required this.queue});

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: queue,
      builder: (context, _) {
        final items = queue.items;
        if (items.isEmpty) return const SizedBox.shrink();

        final failedCount =
            items.where((i) => i.status == UploadStatus.failedPermanent).length;
        final uploadingCount =
            items.where((i) => i.status == UploadStatus.uploading).length;

        final label = uploadingCount > 0
            ? 'Syncing ${items.length} capture${items.length == 1 ? '' : 's'}…'
            : failedCount > 0
                ? '$failedCount upload${failedCount == 1 ? '' : 's'} need attention (${items.length} queued)'
                : '${items.length} pending upload${items.length == 1 ? '' : 's'} · Encrypted offline';

        return Material(
          color: failedCount > 0 ? K.warnSoft : K.accentSoft,
          child: SafeArea(
            bottom: false,
            child: InkWell(
              key: const Key('pending-uploads-banner'),
              onTap: () => showPendingUploadsSheet(context, queue),
              child: Padding(
                padding:
                    const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
                child: Row(
                  children: [
                    Icon(
                      failedCount > 0
                          ? Icons.error_outline
                          : Icons.cloud_sync_outlined,
                      size: 18,
                      color: failedCount > 0 ? K.warn : K.accent,
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Text(
                        label,
                        style: TextStyle(
                          fontSize: 12.5,
                          fontWeight: FontWeight.w600,
                          color: failedCount > 0 ? K.warn : K.ink,
                        ),
                      ),
                    ),
                    TextButton(
                      key: const Key('pending-uploads-retry-all-inline'),
                      onPressed: queue.isUploading ? null : queue.retryAll,
                      child: const Text('Retry'),
                    ),
                    const Icon(Icons.expand_more, size: 18, color: K.ink3),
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

Future<void> showPendingUploadsSheet(
  BuildContext context,
  EncryptedUploadQueue queue,
) =>
    showModalBottomSheet<void>(
      context: context,
      backgroundColor: K.bgElev,
      isScrollControlled: true,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
      ),
      builder: (_) => PendingUploadsSheet(queue: queue),
    );

class PendingUploadsSheet extends StatelessWidget {
  final EncryptedUploadQueue queue;
  const PendingUploadsSheet({super.key, required this.queue});

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: queue,
      builder: (context, _) {
        final items = queue.items;
        return SafeArea(
          child: Padding(
            padding: const EdgeInsets.fromLTRB(20, 18, 20, 24),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Row(
                  children: [
                    const Expanded(
                      child: Text(
                        'Pending Uploads',
                        style: TextStyle(
                          fontSize: 18,
                          fontWeight: FontWeight.w600,
                          color: K.ink,
                        ),
                      ),
                    ),
                    if (items.isNotEmpty)
                      TextButton.icon(
                        key: const Key('sheet-retry-all'),
                        onPressed: queue.isUploading ? null : queue.retryAll,
                        icon: const Icon(Icons.refresh, size: 16),
                        label: const Text('Retry all'),
                      ),
                  ],
                ),
                const SizedBox(height: 6),
                if (items.isEmpty)
                  const Padding(
                    padding: EdgeInsets.symmetric(vertical: 16),
                    child: Text(
                      'All queued captures have synced.',
                      style: TextStyle(color: K.ink3, fontSize: 13),
                    ),
                  )
                else
                  ConstrainedBox(
                    constraints: const BoxConstraints(maxHeight: 360),
                    child: ListView.separated(
                      shrinkWrap: true,
                      itemCount: items.length,
                      separatorBuilder: (_, __) => const SizedBox(height: 8),
                      itemBuilder: (context, i) {
                        final item = items[i];
                        final tone = switch (item.status) {
                          UploadStatus.failedPermanent ||
                          UploadStatus.retryScheduled =>
                            PillTone.warn,
                          UploadStatus.uploading => PillTone.accent,
                          UploadStatus.pending => PillTone.neutral,
                        };
                        return Container(
                          key: Key('queue-item-${item.id}'),
                          padding: const EdgeInsets.all(12),
                          decoration: K.card,
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Row(
                                children: [
                                  Expanded(
                                    child: Text(
                                      item.title,
                                      overflow: TextOverflow.ellipsis,
                                      style: const TextStyle(
                                        fontWeight: FontWeight.w600,
                                        color: K.ink,
                                      ),
                                    ),
                                  ),
                                  Pill(item.statusName, tone: tone),
                                ],
                              ),
                              const SizedBox(height: 4),
                              Text(
                                '${item.kind.label} · Attempt ${item.attempts}/${item.maxAttempts}',
                                style: const TextStyle(
                                  color: K.ink3,
                                  fontSize: 12,
                                ),
                              ),
                              if (item.lastError != null &&
                                  item.lastError!.isNotEmpty) ...[
                                const SizedBox(height: 4),
                                Text(
                                  item.lastError!,
                                  style: const TextStyle(
                                    color: K.danger,
                                    fontSize: 12,
                                  ),
                                ),
                              ],
                              const SizedBox(height: 8),
                              Row(
                                mainAxisAlignment: MainAxisAlignment.end,
                                children: [
                                  TextButton(
                                    key: Key('discard-upload-${item.id}'),
                                    onPressed:
                                        item.status == UploadStatus.uploading
                                            ? null
                                            : () => queue.discardItem(item.id),
                                    child: const Text(
                                      'Discard',
                                      style: TextStyle(color: K.danger),
                                    ),
                                  ),
                                  const SizedBox(width: 6),
                                  FilledButton(
                                    key: Key('retry-upload-${item.id}'),
                                    onPressed:
                                        item.status == UploadStatus.uploading
                                            ? null
                                            : () => queue.retryItem(item.id),
                                    style: FilledButton.styleFrom(
                                      backgroundColor: K.accent,
                                      foregroundColor: K.accentInk,
                                    ),
                                    child: const Text('Retry'),
                                  ),
                                ],
                              ),
                            ],
                          ),
                        );
                      },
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
