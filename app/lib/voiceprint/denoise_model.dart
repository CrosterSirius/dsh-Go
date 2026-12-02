// GTCRN (MIT) speech denoiser from the sherpa-onnx model release. The model is
// small (~0.5 MB), downloaded on first use and pinned; denoising runs in the
// same short-lived isolate as speaker embedding, before the embedding itself.

import 'dart:io';

import 'package:path_provider/path_provider.dart';

import '../voice/voice_model_download.dart';

class DenoiseModelStore {
  DenoiseModelStore({Future<Directory> Function()? support}) : _support = support ?? getApplicationSupportDirectory;

  static const name = 'gtcrn_simple.onnx';
  static const bytes = 535638;
  static const sha256 = 'e77603ac0c23dac3227dd2d7135b3a585cbee2679048aecfa886657d3ae1b534';
  static const revision = 'ccf4b25730940483dbb210d7d251d56e1531d0b4';
  static const repository = 'csukuangfj/speech-enhancement-models';
  static const mirror = 'https://hf-mirror.com/$repository/resolve/$revision/$name';
  static const origin =
      'https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx';

  final Future<Directory> Function() _support;

  Future<Directory> directory() async => Directory('${(await _support()).path}/speech/voiceprint');

  Future<File> file() async => File('${(await directory()).path}/$name');

  Future<String?> installed() async {
    final target = await file();
    if (!await target.exists() || await target.length() != bytes) return null;
    return target.path;
  }

  Future<String> ensure({void Function(int done, int total)? onProgress}) async {
    final existing = await installed();
    if (existing != null) return existing;
    final dir = await directory();
    await dir.create(recursive: true);
    final target = File('${dir.path}/$name');
    final job = VoiceDownloadJob(
      urls: [Uri.parse(mirror), Uri.parse(origin)],
      path: target.path,
      bytes: bytes,
      sha256: sha256,
    );
    final task = await VoiceDownloadTask.start([job]);
    final sub = task.progress.listen((done) => onProgress?.call(done, bytes));
    try {
      await task.done;
    } finally {
      await sub.cancel();
    }
    if (await target.length() != bytes) throw const FileSystemException('Denoiser model is incomplete');
    onProgress?.call(bytes, bytes);
    return target.path;
  }
}
