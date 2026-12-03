// Four guided clips: no headphones, one headphones clip (wired or Bluetooth),
// 1–2 m away, and with a mask. Each is 12–15 seconds (a hard 6 s/SNR gate
// rejects bad ones); the WAV is denoised, embedded and dropped. Only vectors
// are saved. The first two are required; the last two can be added later.

import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../l10n/l10n.dart';
import '../ui/chat/voice/voice_bridge.dart';
import '../ui/settings/settings_widgets.dart';
import '../ui/shell/page_frame.dart';
import 'voiceprint.dart';
import 'voiceprint_controller.dart';
import 'voiceprint_quality.dart';

class VoiceprintEnrollPage extends ConsumerStatefulWidget {
  const VoiceprintEnrollPage({super.key, this.onlyKind});

  /// When set, only this condition is recorded and the other vectors stay.
  final String? onlyKind;

  @override
  ConsumerState<VoiceprintEnrollPage> createState() => _VoiceprintEnrollPageState();
}

class _VoiceprintEnrollPageState extends ConsumerState<VoiceprintEnrollPage> {
  static const _maxSeconds = 15;
  List<String> get _kinds => widget.onlyKind == null ? VoiceprintSample.order : [widget.onlyKind!];

  final _bridge = MethodChannelVoiceBridge();
  final _clips = <String, Float32List>{};
  StreamSubscription<VoiceEvent>? _events;
  Timer? _timer;
  int _step = 0;
  bool _recording = false;
  bool _busy = false;
  bool _stopping = false;
  double _seconds = 0;
  String? _error;

  String get _kind => _kinds[_step];

  static String _titleFor(L10n l10n, String kind) => switch (kind) {
    'speaker' => l10n.voiceprintStepNoHeadphones,
    'headset' => l10n.voiceprintStepHeadphones,
    'distance' => l10n.voiceprintStepDistance,
    _ => l10n.voiceprintStepMask,
  };

  @override
  void dispose() {
    _timer?.cancel();
    unawaited(_events?.cancel());
    if (_recording) unawaited(_bridge.cancel());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final state = ref.watch(voiceprintProvider);
    final stepTitle = _titleFor(l10n, _kind);
    final optional = _step >= 2;
    final hint = switch (_step) {
      1 => l10n.voiceprintStepHintHeadphones,
      2 => l10n.voiceprintStepHintDistance,
      3 => l10n.voiceprintStepHintMask,
      _ => null,
    };
    return AppPage.list(
      title: l10n.voiceprintEnrollTitle,
      children: [
        Padding(padding: const EdgeInsets.fromLTRB(16, 8, 16, 8), child: Text(l10n.voiceprintEnrollIntro)),
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 8),
          child: Container(
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: Theme.of(context).colorScheme.surfaceContainerHighest,
              borderRadius: BorderRadius.circular(12),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(l10n.voiceprintPromptPassage),
                if (hint != null) ...[
                  const SizedBox(height: 8),
                  Text(hint, style: Theme.of(context).textTheme.bodySmall),
                ],
              ],
            ),
          ),
        ),
        SettingsSection(
          children: [
            for (final kind in _kinds)
              if (_clips.containsKey(kind))
                SettingsTile(title: _titleFor(l10n, kind), value: Text(l10n.voiceprintEnrolled)),
            SettingsTile(
              key: const ValueKey('voiceprint-recording-step'),
              title: optional ? '$stepTitle · ${l10n.voiceprintOptional}' : stepTitle,
              value: Text(_recording ? l10n.voiceprintRecording(_seconds.floor()) : ''),
            ),
          ],
        ),
        if (state.model == VoiceprintModelStatus.downloading)
          Padding(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Text(l10n.voiceprintModelDownloading((state.fraction * 100).round())),
                const SizedBox(height: 8),
                LinearProgressIndicator(value: state.fraction),
              ],
            ),
          ),
        if (_error != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 8),
            child: Text(_error!, style: TextStyle(color: Theme.of(context).colorScheme.error)),
          ),
        if (state.error != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 8),
            child: Text(state.error.toString(), style: TextStyle(color: Theme.of(context).colorScheme.error)),
          ),
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 16, 16, 8),
          child: FilledButton(
            key: const ValueKey('voiceprint-record'),
            onPressed: _busy
                ? null
                : _recording
                ? () => unawaited(_stop())
                : () => unawaited(_start()),
            child: Text(
              _busy
                  ? l10n.voiceprintEmbedding
                  : _recording
                  ? l10n.voiceprintStop
                  : l10n.voiceprintStart,
            ),
          ),
        ),
        if (optional && !_recording && !_busy && _clips.length >= 2)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 8),
            child: OutlinedButton(
              key: const ValueKey('voiceprint-skip-remaining'),
              onPressed: () => unawaited(_saveAndExit()),
              child: Text(l10n.voiceprintSkipRemaining),
            ),
          ),
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 24),
          child: TextButton(
            onPressed: _busy ? null : () => Navigator.of(context).pop(false),
            child: Text(l10n.voiceprintEnrollCancel),
          ),
        ),
      ],
    );
  }

  Future<void> _start() async {
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      final controller = ref.read(voiceprintProvider.notifier);
      // Always look for the stronger model; an existing CAM++ file is only a
      // fallback for this new enrolment.
      await controller.ensureModel();
      if (!mounted) return;
      if (ref.read(voiceprintProvider).model != VoiceprintModelStatus.ready) {
        setState(() => _error = context.l10n.voiceprintModelFailed);
        return;
      }
      final caps = await _bridge.capabilities();
      if (!mounted) return;
      if (!caps.recorder) {
        setState(() => _error = context.l10n.voiceprintRecordingFailed);
        return;
      }
      final permission = await _bridge.requestPermission();
      if (!mounted) return;
      if (permission != VoicePermission.granted) {
        setState(() => _error = context.l10n.voiceprintNeedPermission);
        return;
      }
      _events = _bridge.events.listen((event) {
        if (!mounted || !_recording) return;
        if (event is VoiceLimit) unawaited(_stop());
        if (event is VoiceError) {
          setState(() => _error = context.l10n.voiceprintRecordingFailed);
          unawaited(_stop(quit: true));
        }
      });
      await _bridge.startRecorder(maxSeconds: _maxSeconds);
      if (!mounted) return;
      setState(() {
        _recording = true;
        _busy = false;
        _seconds = 0;
      });
      _timer = Timer.periodic(const Duration(milliseconds: 100), (_) {
        if (mounted && _recording) setState(() => _seconds += 0.1);
      });
    } on Object {
      await _events?.cancel();
      _events = null;
      await _bridge.cancel();
      if (mounted) setState(() => _error = context.l10n.voiceprintRecordingFailed);
    } finally {
      if (mounted && !_recording) setState(() => _busy = false);
    }
  }

  Future<void> _stop({bool quit = false}) async {
    if (!_recording || _stopping) return;
    _stopping = true;
    _timer?.cancel();
    _timer = null;
    await _events?.cancel();
    _events = null;
    Uint8List? wav;
    try {
      wav = await _bridge.stop();
    } on Object {
      wav = null;
    }
    if (!mounted) return;
    setState(() {
      _recording = false;
      _stopping = false;
    });
    if (quit) {
      setState(() => _busy = false);
      return;
    }
    if (wav == null) {
      setState(() {
        _error = context.l10n.voiceprintRecordingFailed;
        _busy = false;
      });
      return;
    }
    final quality = checkVoiceprintQuality(wav);
    if (!quality.ok) {
      setState(() {
        _error = switch (quality.issue) {
          VoiceprintQualityIssue.tooShort => context.l10n.voiceprintTooShort,
          VoiceprintQualityIssue.silent || VoiceprintQualityIssue.lowSnr => context.l10n.voiceprintLowSnr,
          VoiceprintQualityIssue.badFormat || VoiceprintQualityIssue.ok => context.l10n.voiceprintRecordingFailed,
        };
        _busy = false;
      });
      return;
    }
    setState(() => _busy = true);
    final embedding = await ref.read(voiceprintProvider.notifier).embedClip(wav);
    if (!mounted) return;
    if (embedding == null) {
      setState(() {
        _error = context.l10n.voiceprintRecordingFailed;
        _busy = false;
      });
      return;
    }
    _clips[_kind] = embedding;
    if (_step < _kinds.length - 1) {
      setState(() {
        _step++;
        _busy = false;
        _seconds = 0;
      });
      return;
    }
    await _saveAndExit();
  }

  Future<void> _saveAndExit() async {
    if (widget.onlyKind == null && _clips.length < 2) return;
    setState(() => _busy = true);
    final clips = <(String, Float32List)>[];
    for (final kind in _kinds) {
      final embedding = _clips[kind];
      if (embedding != null) clips.add((kind, embedding));
    }
    final saved = widget.onlyKind == null
        ? await ref.read(voiceprintProvider.notifier).saveEnrollment(clips)
        : await ref.read(voiceprintProvider.notifier).saveSample(widget.onlyKind!, clips.single.$2);
    if (!mounted) return;
    if (!saved) {
      setState(() {
        _error = context.l10n.voiceprintRecordingFailed;
        _busy = false;
      });
      return;
    }
    Navigator.of(context).pop(true);
  }
}
