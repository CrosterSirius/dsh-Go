// The speaker-embedding model is downloaded on first use (about 27 MB),
// checked against a pinned SHA-256, and kept in App support. The two sources
// are the same file on Hugging Face's mirror and origin; ModelScope does not
// serve this exact 3D-Speaker export.

import 'dart:async';
import 'dart:io';

import 'package:path_provider/path_provider.dart';

import '../voice/voice_model_download.dart';

class SpeakerModelStore {
  SpeakerModelStore({Future<Directory> Function()? support}) : _support = support ?? getApplicationSupportDirectory;

  static const fileName = '3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx';
  static const bytes = 28281139;
  static const sha256 = 'e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25';
  static const revision = 'a8055d6daef723a6a4ecf4de233708575bf4994f';
  static const repository = 'csukuangfj/speaker-embedding-models';

  final Future<Directory> Function() _support;

  Future<Directory> directory() async => Directory('${(await _support()).path}/speech/voiceprint');

  Future<File> file() async => File('${(await directory()).path}/$fileName');

  Future<String?> installed() async {
    final target = await file();
    if (!await target.exists() || await target.length() != bytes) return null;
    return target.path;
  }

  /// Downloads if needed; [onProgress] gets bytes in place.
  Future<String> ensure({void Function(int done, int total)? onProgress}) async {
    final existing = await installed();
    if (existing != null) return existing;
    final dir = await directory();
    await dir.create(recursive: true);
    final target = File('${dir.path}/$fileName');
    final job = VoiceDownloadJob(
      urls: [
        for (final host in const ['https://hf-mirror.com', 'https://huggingface.co'])
          Uri.parse('$host/$repository/resolve/$revision/$fileName'),
      ],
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
    if (await target.length() != bytes) {
      throw const FileSystemException('Speaker model is incomplete');
    }
    onProgress?.call(bytes, bytes);
    return target.path;
  }
}
