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
