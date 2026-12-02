// Two guided clips (no headphones, then headphones), 8–10 seconds each. The
// WAV is embedded immediately and dropped; only the two embeddings are saved.

import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../l10n/l10n.dart';
import '../ui/chat/voice/voice_bridge.dart';
import '../ui/settings/settings_widgets.dart';
import '../ui/shell/page_frame.dart';
import 'voiceprint_controller.dart';

class VoiceprintEnrollPage extends ConsumerStatefulWidget {
  const VoiceprintEnrollPage({super.key});

  @override
  ConsumerState<VoiceprintEnrollPage> createState() => _VoiceprintEnrollPageState();
}

class _VoiceprintEnrollPageState extends ConsumerState<VoiceprintEnrollPage> {
  static const _maxSeconds = 10;
  static const _minSeconds = 8.0;

  final _bridge = MethodChannelVoiceBridge();
  StreamSubscription<VoiceEvent>? _events;
  Timer? _timer;
  Float32List? _speaker;
  int _step = 0;
  bool _recording = false;
  bool _busy = false;
  bool _stopping = false;
  double _seconds = 0;
  String? _error;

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
    final stepTitle = _step == 0 ? l10n.voiceprintStepNoHeadphones : l10n.voiceprintStepHeadphones;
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
            child: Text(l10n.voiceprintPromptPassage),
          ),
        ),
        SettingsSection(
          children: [
            if (_step == 1 && _speaker != null)
              SettingsTile(title: l10n.voiceprintStepNoHeadphones, value: Text(l10n.voiceprintEnrolled)),
            SettingsTile(
              key: const ValueKey('voiceprint-recording-step'),
              title: stepTitle,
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
      if (ref.read(voiceprintProvider).model != VoiceprintModelStatus.ready) {
        await controller.ensureModel();
      }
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
    if (wav == null || wav.length < 44) {
      setState(() {
        _error = context.l10n.voiceprintRecordingFailed;
        _busy = false;
      });
      return;
    }
    final seconds = (wav.length - 44) / (16000 * 2);
    if (seconds < _minSeconds) {
      setState(() {
        _error = context.l10n.voiceprintTooShort;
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
    if (_step == 0) {
      _speaker = embedding;
      setState(() {
        _step = 1;
        _busy = false;
        _seconds = 0;
      });
      return;
    }
    final saved = await ref.read(voiceprintProvider.notifier).saveEnrollment(_speaker!, embedding);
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
