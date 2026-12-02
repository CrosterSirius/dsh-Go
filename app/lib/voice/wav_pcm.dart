// The PCM inside the canonical WAV the native recorder returns (RIFF/WAVE,
// 16 kHz mono PCM16). Callers that only need samples use `wavPcm`; callers
// that must be sure about the format use `wavPcm16kMono`.

import 'dart:typed_data';

Uint8List? wavPcm(Uint8List bytes) {
  if (bytes.length < 44) return null;
  if (String.fromCharCodes(bytes.sublist(0, 4)) != 'RIFF' || String.fromCharCodes(bytes.sublist(8, 12)) != 'WAVE') {
    return null;
  }
  final view = ByteData.sublistView(bytes);
  var at = 12;
  while (at + 8 <= bytes.length) {
    final id = String.fromCharCodes(bytes.sublist(at, at + 4));
    final size = view.getUint32(at + 4, Endian.little);
    final start = at + 8;
    if (id == 'data') {
      final end = start + size > bytes.length ? bytes.length : start + size;
      return Uint8List.sublistView(bytes, start, end);
    }
    at = start + size + (size.isOdd ? 1 : 0);
  }
  return null;
}

/// The `fmt ` chunk's sample rate, or null when the file is not a WAV.
int? wavSampleRate(Uint8List bytes) {
  if (bytes.length < 44) return null;
  final view = ByteData.sublistView(bytes);
  var at = 12;
  while (at + 8 <= bytes.length) {
    final id = String.fromCharCodes(bytes.sublist(at, at + 4));
    final size = view.getUint32(at + 4, Endian.little);
    final start = at + 8;
    if (id == 'fmt ' && start + 8 <= bytes.length) return view.getUint32(start + 4, Endian.little);
    at = start + size + (size.isOdd ? 1 : 0);
  }
  return null;
}

/// Linear resample of mono PCM16 from [from] Hz to 16 kHz.
Uint8List resample16k(Uint8List pcm, int from) {
  if (from == 16000 || pcm.length < 4) return pcm;
  final input = pcm.buffer.asInt16List(pcm.offsetInBytes, pcm.length ~/ 2);
  final count = (input.length * 16000 / from).round();
  final out = Int16List(count);
  for (var i = 0; i < count; i++) {
    final pos = i * from / 16000;
    final index = pos.floor();
    final next = index + 1 < input.length ? index + 1 : index;
    final frac = pos - index;
    out[i] = (input[index] * (1 - frac) + input[next] * frac).round();
  }
  return out.buffer.asUint8List();
}

/// Returns the data chunk only when the format is exactly 16 kHz mono PCM16.
Uint8List? wavPcm16kMono(Uint8List bytes) {
  final pcm = wavPcm(bytes);
  if (pcm == null) return null;
  final view = ByteData.sublistView(bytes);
  var at = 12;
  while (at + 8 <= bytes.length) {
    final id = String.fromCharCodes(bytes.sublist(at, at + 4));
    final size = view.getUint32(at + 4, Endian.little);
    final start = at + 8;
    if (id == 'fmt ') {
      if (size < 16 || start + 16 > bytes.length) return null;
      final format = view.getUint16(start, Endian.little);
      final channels = view.getUint16(start + 2, Endian.little);
      final rate = view.getUint32(start + 4, Endian.little);
      final bits = view.getUint16(start + 14, Endian.little);
      if (format != 1 || channels != 1 || rate != 16000 || bits != 16) return null;
      return pcm;
    }
    at = start + size + (size.isOdd ? 1 : 0);
  }
  return null;
}
