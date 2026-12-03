// 设置 › 语音 › 声纹: the persisted profile, its model download, and the
// enrolment embeddings. The YOYO verifier reads the same store directly.

import 'dart:async';
import 'dart:typed_data';

import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:path_provider/path_provider.dart';

import 'speaker_embedder.dart';
import 'speaker_model.dart';
import 'voiceprint.dart';
import 'voiceprint_backup.dart';
import 'voiceprint_store.dart';

enum VoiceprintModelStatus { absent, downloading, ready, failed }

class VoiceprintState {
  const VoiceprintState({
    this.profile = const VoiceprintProfile(),
    this.model = VoiceprintModelStatus.absent,
    this.done = 0,
    this.total = SpeakerModelStore.bytes,
    this.error,
    this.loading = true,
  });

  final VoiceprintProfile profile;
  final VoiceprintModelStatus model;
  final int done;
  final int total;
  final Object? error;
  final bool loading;

  double get fraction => total <= 0 ? 0 : (done / total).clamp(0, 1);
  bool get modelReady => model == VoiceprintModelStatus.ready;

  VoiceprintState copyWith({
    VoiceprintProfile? profile,
    VoiceprintModelStatus? model,
    int? done,
    int? total,
    Object? error,
    bool clearError = false,
    bool? loading,
  }) => VoiceprintState(
    profile: profile ?? this.profile,
    model: model ?? this.model,
    done: done ?? this.done,
    total: total ?? this.total,
    error: clearError ? null : (error ?? this.error),
    loading: loading ?? this.loading,
  );
}

class VoiceprintController extends Notifier<VoiceprintState> {
  late final VoiceprintStore _store = ref.watch(voiceprintStoreProvider);
  late final SpeakerModelStore _model = SpeakerModelStore(support: getApplicationSupportDirectory);
  late final SpeakerEmbedder _embedder = SpeakerEmbedder(model: _model);
  int _generation = 0;
  String? _modelUsed;
  late Future<void> _loaded;

  @override
  VoiceprintState build() {
    final generation = ++_generation;
    _loaded = _load(generation);
    unawaited(_loaded);
    return const VoiceprintState();
  }

  bool _alive(int generation) => ref.mounted && generation == _generation;

  Future<void> _load(int generation) async {
    try {
      final profile = await _store.load();
      final path = await _model.installed();
      if (!_alive(generation)) return;
      state = VoiceprintState(
        profile: profile,
        model: path == null ? VoiceprintModelStatus.absent : VoiceprintModelStatus.ready,
        loading: false,
      );
    } catch (error) {
      if (_alive(generation)) state = state.copyWith(error: error, loading: false);
    }
  }

  Future<void> refresh() async {
    await _load(++_generation);
  }

  Future<void> setEnabled(bool enabled) async {
    await _loaded;
    final profile = (await _store.load()).copyWith(enabled: enabled, updatedAt: _now());
    await _save(profile);
    if (enabled && profile.enrolled) unawaited(ensureModel());
  }

  Future<void> setSensitivity(VoiceprintSensitivity sensitivity) async {
    await _loaded;
    await _save((await _store.load()).copyWith(sensitivity: sensitivity, updatedAt: _now()));
  }

  Future<void> delete() async {
    await _loaded;
    await _save((await _store.load()).copyWith(samples: const [], updatedAt: _now()));
  }

  Future<void> ensureModel() async {
    await _loaded;
    if (state.model == VoiceprintModelStatus.downloading) return;
    final generation = _generation;
    state = state.copyWith(model: VoiceprintModelStatus.downloading, done: 0, clearError: true);
    try {
      await _model.ensure(
        onProgress: (done, total) {
          if (_alive(generation)) state = state.copyWith(done: done, total: total);
        },
      );
      if (_alive(generation)) {
        state = state.copyWith(model: VoiceprintModelStatus.ready, done: state.total);
      }
    } catch (error) {
      if (_alive(generation)) state = state.copyWith(model: VoiceprintModelStatus.failed, error: error);
    }
  }

  /// Embeds one enrolment clip. The model is downloaded first if needed.
  Future<Float32List?> embedClip(Uint8List wav) async {
    await ensureModel();
    if (state.model != VoiceprintModelStatus.ready) return null;
    try {
      final embedding = await _embedder.embedWav(wav);
      if (embedding != null) {
        final path = await _model.installed();
        if (path != null) _modelUsed = SpeakerModelStore.nameOfPath(path);
      }
      return embedding;
    } catch (error) {
      state = state.copyWith(error: error);
      return null;
    }
  }

  /// [clips] are (kind, embedding): speaker and headset are required; distance
  /// and mask are optional. Duplicate kinds keep the last clip (the old
  /// wired/Bluetooth split is folded into one headset condition).
  Future<bool> saveEnrollment(List<(String, Float32List)> clips) async {
    await _loaded;
    final byKind = <String, Float32List>{};
    for (final (kind, embedding) in clips) {
      if (VoiceprintSample.kinds.contains(kind)) byKind[kind] = embedding;
    }
    if (!byKind.containsKey('speaker') || !byKind.containsKey('headset')) {
      state = state.copyWith(error: StateError('incomplete voiceprint enrolment'));
      return false;
    }
    final now = _now();
    final current = await _store.load();
    final samples = <VoiceprintSample>[];
    for (final kind in VoiceprintSample.order) {
      final fresh = byKind[kind];
      if (fresh != null) {
        samples.add(VoiceprintSample(kind: kind, embedding: fresh.toList(growable: false), updatedAt: now));
      } else {
        // A re-enrolment that skips the optional conditions keeps the old
        // distance/mask vectors instead of silently deleting them.
        samples.addAll(current.samples.where((sample) => sample.kind == kind));
      }
    }
    final profile = current.copyWith(
      samples: samples,
      model: _modelUsed ?? SpeakerModelStore.primary.name,
      updatedAt: now,
    );
    try {
      await _save(profile);
      return true;
    } catch (error) {
      state = state.copyWith(error: error);
      return false;
    }
  }

  /// Adds or replaces one condition's vector, keeping every other sample.
  Future<bool> saveSample(String kind, Float32List embedding) async {
    await _loaded;
    if (!VoiceprintSample.kinds.contains(kind)) return false;
    final now = _now();
    final current = await _store.load();
    final samples = <VoiceprintSample>[
      for (final sample in current.samples)
        if (sample.kind != kind) sample,
      VoiceprintSample(kind: kind, embedding: embedding.toList(growable: false), updatedAt: now),
    ]..sort((a, b) => VoiceprintSample.order.indexOf(a.kind).compareTo(VoiceprintSample.order.indexOf(b.kind)));
    final profile = current.copyWith(
      samples: samples,
      model: _modelUsed ?? current.model,
      updatedAt: now,
    );
    try {
      await _save(profile);
      return true;
    } catch (error) {
      state = state.copyWith(error: error);
      return false;
    }
  }

  Future<void> _save(VoiceprintProfile profile) async {
    await _store.save(profile);
    state = state.copyWith(profile: profile);
    ref.read(voiceprintBackupProvider).requestSync();
  }

  static int _now() => DateTime.now().millisecondsSinceEpoch ~/ 1000;
}

final voiceprintProvider = NotifierProvider<VoiceprintController, VoiceprintState>(VoiceprintController.new);
