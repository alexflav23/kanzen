import 'dart:typed_data';
import 'package:flutter/material.dart';

import '../capture/capture_source.dart';
import '../capture/encrypted_upload_queue.dart';
import '../state/session.dart';
import '../theme.dart';
import '../widgets/pill.dart';

/// Issue #23 AC1 — Capture-first screen supporting Receipts, Documents, and
/// Asset/Vehicle Photos with camera + file picker, preview, title, category,
/// optional target entity link, and durable encrypted offline queuing.
class CaptureScreen extends StatefulWidget {
  final CaptureKind initialKind;
  final String? initialTargetType;
  final String? initialTargetId;
  final MediaCaptureSource? mediaSource;
  final bool embedded;

  const CaptureScreen({
    super.key,
    this.initialKind = CaptureKind.receipt,
    this.initialTargetType,
    this.initialTargetId,
    this.mediaSource,
    this.embedded = false,
  });

  @override
  State<CaptureScreen> createState() => _CaptureScreenState();
}

class _CaptureScreenState extends State<CaptureScreen> {
  late CaptureKind _kind = widget.initialKind;
  late String _category = widget.initialKind.defaultCategory;
  late String _targetType = widget.initialTargetType ?? 'none';

  final TextEditingController _titleCtrl = TextEditingController();
  late final TextEditingController _targetIdCtrl =
      TextEditingController(text: widget.initialTargetId ?? '');
  final TextEditingController _merchantCtrl = TextEditingController();
  final TextEditingController _amountMinorCtrl = TextEditingController();

  final String _currency = 'GBP';
  CapturedMedia? _captured;
  String? _statusMessage;
  bool _isError = false;
  bool _submitting = false;

  @override
  void dispose() {
    _titleCtrl.dispose();
    _targetIdCtrl.dispose();
    _merchantCtrl.dispose();
    _amountMinorCtrl.dispose();
    super.dispose();
  }

  MediaCaptureSource _source(Session s) =>
      widget.mediaSource ?? s.mediaCaptureSource;

  void _selectKind(CaptureKind next) {
    setState(() {
      _kind = next;
      if (!next.categoryOptions.contains(_category)) {
        _category = next.defaultCategory;
      }
      if (next == CaptureKind.assetPhoto && _targetType == 'none') {
        _targetType = 'asset';
      }
    });
  }

  Future<void> _takePhoto(Session session) async {
    setState(() {
      _statusMessage = null;
      _isError = false;
    });
    try {
      final media = await _source(session).captureFromCamera(kind: _kind);
      if (media == null || !mounted) return;
      setState(() {
        _captured = media;
        if (_titleCtrl.text.trim().isEmpty) {
          _titleCtrl.text = _stripExtension(media.fileName);
        }
      });
    } on CaptureException catch (e) {
      if (!mounted) return;
      setState(() {
        _statusMessage = e.message;
        _isError = true;
      });
    }
  }

  Future<void> _pickFile(Session session) async {
    setState(() {
      _statusMessage = null;
      _isError = false;
    });
    try {
      final media = await _source(session).pickFile(
        allowedMimeTypes: const <String>[
          'image/jpeg',
          'image/png',
          'application/pdf',
        ],
      );
      if (media == null || !mounted) return;
      setState(() {
        _captured = media;
        if (_titleCtrl.text.trim().isEmpty) {
          _titleCtrl.text = _stripExtension(media.fileName);
        }
      });
    } on CaptureException catch (e) {
      if (!mounted) return;
      setState(() {
        _statusMessage = e.message;
        _isError = true;
      });
    }
  }

  Future<void> _submit(Session session) async {
    final media = _captured;
    if (media == null || _submitting) return;
    setState(() {
      _submitting = true;
      _statusMessage = null;
      _isError = false;
    });

    final targetId = _targetIdCtrl.text.trim();
    final hasTarget = _targetType != 'none' && targetId.isNotEmpty;
    final parsedTotal = int.tryParse(_amountMinorCtrl.text.trim());

    final outcome = await session.uploadQueue.enqueue(
      CaptureSubmission(
        kind: _kind,
        title: _titleCtrl.text.trim().isEmpty
            ? media.fileName
            : _titleCtrl.text.trim(),
        fileName: media.fileName,
        mimeType: media.mimeType,
        bytes: media.bytes,
        category: _category,
        targetType: hasTarget ? _targetType : null,
        targetId: hasTarget ? targetId : null,
        merchant:
            _kind == CaptureKind.receipt && _merchantCtrl.text.trim().isNotEmpty
                ? _merchantCtrl.text.trim()
                : null,
        totalMinor: _kind == CaptureKind.receipt ? parsedTotal : null,
        currency: _kind == CaptureKind.receipt ? _currency : null,
      ),
    );

    if (outcome.deduplicated) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _statusMessage =
            'Already captured — identical content (${outcome.sha256.substring(0, 8)}) was deduplicated.';
        _isError = false;
      });
      return;
    }

    final uploaded = await session.uploadQueue.processDue();
    if (!mounted) return;

    if (uploaded > 0 && !session.uploadQueue.hasPending) {
      setState(() {
        _submitting = false;
        _captured = null;
        _statusMessage =
            'Uploaded — immutable original stored and queued for Triage review.';
      });
      if (!widget.embedded && Navigator.of(context).canPop()) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('Uploaded — ready for review in Triage.'),
          ),
        );
        Navigator.of(context).pop();
      }
    } else {
      setState(() {
        _submitting = false;
        _captured = null;
        _statusMessage =
            'Saved to encrypted offline queue — will sync automatically when back online.';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final session = SessionScope.of(context);
    final categories = _kind.categoryOptions;

    final content = ListView(
      padding: const EdgeInsets.all(20),
      children: [
        const Text(
          'Capture',
          style: TextStyle(
            fontSize: 28,
            fontWeight: FontWeight.w600,
            color: K.ink,
            letterSpacing: -0.5,
          ),
        ),
        const SizedBox(height: 4),
        const Text(
          'Snap a receipt, document, or asset photo. Encrypted offline when disconnected; nothing auto-commits until confirmed in Triage.',
          style: TextStyle(color: K.ink3, fontSize: 13, height: 1.35),
        ),
        const SizedBox(height: 16),

        // Capture kind selector
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: [
            for (final k in CaptureKind.values)
              ChoiceChip(
                key: Key('capture-kind-${k.name}'),
                label: Text(k.label),
                selected: _kind == k,
                onSelected: (_) => _selectKind(k),
              ),
          ],
        ),
        const SizedBox(height: 16),

        // Camera & File Picker actions
        Row(
          children: [
            Expanded(
              child: FilledButton.icon(
                key: const Key('capture-camera-button'),
                onPressed: _submitting ? null : () => _takePhoto(session),
                style: FilledButton.styleFrom(
                  backgroundColor: K.accent,
                  foregroundColor: K.accentInk,
                  padding: const EdgeInsets.symmetric(vertical: 12),
                ),
                icon: const Icon(Icons.camera_alt_outlined, size: 18),
                label: const Text('Take Photo'),
              ),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: OutlinedButton.icon(
                key: const Key('capture-file-button'),
                onPressed: _submitting ? null : () => _pickFile(session),
                style: OutlinedButton.styleFrom(
                  foregroundColor: K.ink,
                  side: const BorderSide(color: K.line),
                  padding: const EdgeInsets.symmetric(vertical: 12),
                ),
                icon: const Icon(Icons.attach_file, size: 18),
                label: const Text('Choose File'),
              ),
            ),
          ],
        ),
        const SizedBox(height: 16),

        // Preview card
        if (_captured != null) ...[
          _PreviewCard(media: _captured!),
          const SizedBox(height: 16),
        ],

        if (_statusMessage != null) ...[
          Container(
            key: const Key('capture-status-banner'),
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: _isError ? K.warnSoft : K.accentSoft,
              borderRadius: BorderRadius.circular(10),
            ),
            child: Text(
              _statusMessage!,
              style: TextStyle(
                color: _isError ? K.danger : K.ink,
                fontSize: 13,
              ),
            ),
          ),
          const SizedBox(height: 16),
        ],

        // Metadata form
        Container(
          padding: const EdgeInsets.all(16),
          decoration: K.card,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              TextField(
                key: const Key('capture-title-input'),
                controller: _titleCtrl,
                decoration: const InputDecoration(
                  labelText: 'Title',
                  hintText: 'e.g. Waitrose receipt or Patek certificate',
                  isDense: true,
                ),
              ),
              const SizedBox(height: 12),
              DropdownButtonFormField<String>(
                key: const Key('capture-category-dropdown'),
                initialValue: categories.contains(_category)
                    ? _category
                    : categories.first,
                decoration: const InputDecoration(
                  labelText: 'Category',
                  isDense: true,
                ),
                items: [
                  for (final c in categories)
                    DropdownMenuItem<String>(
                      value: c,
                      child: Text(c.replaceAll('_', ' ')),
                    ),
                ],
                onChanged: (val) {
                  if (val != null) setState(() => _category = val);
                },
              ),
              if (_kind == CaptureKind.receipt) ...[
                const SizedBox(height: 12),
                Row(
                  children: [
                    Expanded(
                      flex: 2,
                      child: TextField(
                        key: const Key('capture-merchant-input'),
                        controller: _merchantCtrl,
                        decoration: const InputDecoration(
                          labelText: 'Merchant (optional)',
                          isDense: true,
                        ),
                      ),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: TextField(
                        key: const Key('capture-amount-input'),
                        controller: _amountMinorCtrl,
                        keyboardType: TextInputType.number,
                        decoration: InputDecoration(
                          labelText: 'Minor ($_currency)',
                          isDense: true,
                        ),
                      ),
                    ),
                  ],
                ),
              ],
              const SizedBox(height: 12),
              Row(
                children: [
                  Expanded(
                    child: DropdownButtonFormField<String>(
                      key: const Key('capture-target-type-dropdown'),
                      initialValue: _targetType,
                      decoration: const InputDecoration(
                        labelText: 'Link to entity',
                        isDense: true,
                      ),
                      items: const [
                        DropdownMenuItem(value: 'none', child: Text('None')),
                        DropdownMenuItem(value: 'asset', child: Text('Asset')),
                        DropdownMenuItem(
                            value: 'vehicle', child: Text('Vehicle')),
                        DropdownMenuItem(
                            value: 'property', child: Text('Property')),
                      ],
                      onChanged: (val) {
                        if (val != null) setState(() => _targetType = val);
                      },
                    ),
                  ),
                  if (_targetType != 'none') ...[
                    const SizedBox(width: 10),
                    Expanded(
                      child: TextField(
                        key: const Key('capture-target-id-input'),
                        controller: _targetIdCtrl,
                        decoration: const InputDecoration(
                          labelText: 'Target ID',
                          hintText: 'Entity UUID / ID',
                          isDense: true,
                        ),
                      ),
                    ),
                  ],
                ],
              ),
            ],
          ),
        ),
      ],
    );

    final fullBody = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Expanded(child: content),
        Container(
          padding: const EdgeInsets.fromLTRB(20, 10, 20, 16),
          decoration: const BoxDecoration(
            color: K.bgElev,
            border: Border(top: BorderSide(color: K.line)),
          ),
          child: FilledButton.icon(
            key: const Key('capture-submit-button'),
            onPressed: (_captured != null && !_submitting)
                ? () => _submit(session)
                : null,
            style: FilledButton.styleFrom(
              backgroundColor: K.accent,
              foregroundColor: K.accentInk,
              padding: const EdgeInsets.symmetric(vertical: 14),
            ),
            icon: _submitting
                ? const SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(
                      strokeWidth: 2,
                      color: K.accentInk,
                    ),
                  )
                : const Icon(Icons.cloud_upload_outlined, size: 18),
            label: Text(_submitting ? 'Saving…' : 'Save & Upload'),
          ),
        ),
      ],
    );

    if (widget.embedded) {
      return SafeArea(child: fullBody);
    }

    return Scaffold(
      backgroundColor: K.bg,
      appBar: AppBar(
        backgroundColor: K.bg,
        surfaceTintColor: Colors.transparent,
        title: const Text(
          'New Capture',
          style: TextStyle(
            fontSize: 17,
            fontWeight: FontWeight.w600,
            color: K.ink,
          ),
        ),
      ),
      body: SafeArea(child: fullBody),
    );
  }

  static String _stripExtension(String name) {
    final idx = name.lastIndexOf('.');
    return idx > 0 ? name.substring(0, idx) : name;
  }
}

class _PreviewCard extends StatelessWidget {
  final CapturedMedia media;
  const _PreviewCard({required this.media});

  static bool _hasValidRasterSignature(Uint8List bytes) {
    if (bytes.length >= 8 &&
        bytes[0] == 0x89 &&
        bytes[1] == 0x50 &&
        bytes[2] == 0x4E &&
        bytes[3] == 0x47) {
      return true; // PNG
    }
    if (bytes.length >= 4 &&
        bytes[0] == 0xFF &&
        bytes[1] == 0xD8 &&
        bytes[bytes.length - 2] == 0xFF &&
        bytes[bytes.length - 1] == 0xD9) {
      return true; // Complete JPEG
    }
    return false;
  }

  @override
  Widget build(BuildContext context) {
    final shaPrefix =
        EncryptedUploadQueue.computeSha256Hex(media.bytes).substring(0, 12);
    final canRenderRaster = media.mimeType.startsWith('image/') &&
        _hasValidRasterSignature(media.bytes);

    return Container(
      key: const Key('capture-preview-card'),
      padding: const EdgeInsets.all(14),
      decoration: K.card,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(
                media.mimeType == 'application/pdf'
                    ? Icons.picture_as_pdf_outlined
                    : Icons.image_outlined,
                color: K.accent,
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      media.fileName,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontWeight: FontWeight.w600,
                        color: K.ink,
                        fontSize: 14,
                      ),
                    ),
                    Text(
                      '${media.mimeType} · ${media.bytes.length} bytes · sha256:$shaPrefix…',
                      style: const TextStyle(color: K.ink3, fontSize: 11.5),
                    ),
                  ],
                ),
              ),
              const Pill('Preview', tone: PillTone.accent),
            ],
          ),
          if (canRenderRaster) ...[
            const SizedBox(height: 10),
            ClipRRect(
              borderRadius: BorderRadius.circular(10),
              child: Image.memory(
                media.bytes,
                height: 140,
                width: double.infinity,
                fit: BoxFit.cover,
                errorBuilder: (_, __, ___) => const SizedBox.shrink(),
              ),
            ),
          ],
        ],
      ),
    );
  }
}
