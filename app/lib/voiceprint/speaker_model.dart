// Speaker-embedding models, downloaded on first use and pinned by SHA-256.
// The stronger Chinese model is ERes2NetV2 (3D-Speaker, 16 kHz); CAM++ is the
// smaller fallback when that download fails. Inference never assumes a fixed
// embedding dimension: the extractor reports whatever the model produces.

import 'dart:async';
import 'dart:io';

import 'package:path_provider/path_provider.dart';

import '../voice/voice_model_download.dart';

class SpeakerModelSpec {
  const SpeakerModelSpec({
    required this.name,
    required this.bytes,
    required this.sha256,
    required this.revision,
    required this.repository,
  });

  final String name;
  final int bytes;
  final String sha256;
  final String revision;
  final String repository;

  List<Uri> get urls => [
    for (final host in const ['https://hf-mirror.com', 'https://huggingface.co'])
      Uri.parse('$host/$repository/resolve/$revision/$name'),
  ];
}

class SpeakerModelStore {
  SpeakerModelStore({Future<Directory> Function()? support}) : _support = support ?? getApplicationSupportDirectory;

  /// Stronger Chinese model (ERes2NetV2, 16 kHz, 3D-Speaker).
  static const primary = SpeakerModelSpec(
    name: '3dspeaker_speech_eres2netv2_sv_zh-cn_16k-common.onnx',
    bytes: 71441527,
    sha256: 'eda0bf86422a9725a3523d5a1d3d75dedf340664e0ba65cfc1c7b2a78b6cf0b5',
    revision: 'a8055d6daef723a6a4ecf4de233708575bf4994f',
    repository: 'csukuangfj/speaker-embedding-models',
  );

  /// Download fallback when the stronger model cannot be fetched.
  static const fallback = SpeakerModelSpec(
    name: '3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx',
    bytes: 28281139,
    sha256: 'e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25',
    revision: 'a8055d6daef723a6a4ecf4de233708575bf4994f',
    repository: 'csukuangfj/speaker-embedding-models',
  );

  /// Default download size shown before a model is chosen.
  static const bytes = 71441527;

  static const specs = [primary, fallback];

  final Future<Directory> Function() _support;

  Future<Directory> directory() async => Directory('${(await _support()).path}/speech/voiceprint');

  Future<File> fileFor(SpeakerModelSpec spec) async => File('${(await directory()).path}/${spec.name}');

  Future<String?> installedFor(SpeakerModelSpec spec) async {
    final target = await fileFor(spec);
    if (await target.exists() && await target.length() == spec.bytes) return target.path;
    return null;
  }

  Future<String?> primaryInstalled() => installedFor(primary);

  Future<String?> installed() async {
    for (final spec in specs) {
      final path = await installedFor(spec);
      if (path != null) return path;
    }
    return null;
  }

  static SpeakerModelSpec? specFor(String name) {
    for (final spec in specs) {
      if (spec.name == name) return spec;
    }
    return null;
  }

  static String nameOfPath(String path) => path.split(Platform.pathSeparator).last;

  /// Picks the model that produced the stored vectors. An empty [modelName]
  /// is an S4 profile: its vectors came from CAM++, so the fallback keeps them
  /// usable. Otherwise only that exact model is used; if it is gone, the gate
  /// fails closed and asks the person to re-enrol.
  Future<String> ensureFor(String modelName, {void Function(int done, int total)? onProgress}) async {
    final wanted = modelName.isEmpty ? fallback : specFor(modelName);
    if (wanted == null) throw SpeakerModelUnavailable(StateError('unknown speaker model $modelName'));
    final target = await fileFor(wanted);
    if (await target.exists() && await target.length() == wanted.bytes) return target.path;
    return _download(wanted, onProgress);
  }

  /// Downloads the primary model; if that fails, the fallback. Returns the
  /// model file actually usable. [onProgress] reports bytes for one model at a
  /// time (the total can change when the fallback starts).
  Future<String> ensure({void Function(int done, int total)? onProgress}) async {
    final primaryPath = await primaryInstalled();
    if (primaryPath != null) return primaryPath;
    try {
      return await _download(primary, onProgress);
    } on Object {
      // Fall back below.
    }
    final fallbackPath = await installedFor(fallback);
    if (fallbackPath != null) return fallbackPath;
    try {
      return await _download(fallback, onProgress);
    } on Object catch (error) {
      throw SpeakerModelUnavailable(error);
    }
  }

  Future<String> _download(SpeakerModelSpec spec, void Function(int done, int total)? onProgress) async {
    final dir = await directory();
    await dir.create(recursive: true);
    final target = File('${dir.path}/${spec.name}');
    final job = VoiceDownloadJob(urls: spec.urls, path: target.path, bytes: spec.bytes, sha256: spec.sha256);
    final task = await VoiceDownloadTask.start([job]);
    final sub = task.progress.listen((done) => onProgress?.call(done, spec.bytes));
    try {
      await task.done;
    } finally {
      await sub.cancel();
    }
    if (await target.length() != spec.bytes) {
      throw const FileSystemException('Speaker model is incomplete');
    }
    onProgress?.call(spec.bytes, spec.bytes);
    return target.path;
  }
}

class SpeakerModelUnavailable implements Exception {
  const SpeakerModelUnavailable(this.cause);
  final Object? cause;

  @override
  String toString() => 'SpeakerModelUnavailable(${cause ?? 'no source'})';
}
