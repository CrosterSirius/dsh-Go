// 通知朗读的短句：短信正文常常很长，整条念完又慢又吵。
// 只影响“念出来”的那一句，转发给助手的原文仍是完整内容。

/// 短信播报的正文上限（不含「短信，发件人：」前缀）。
const int smsSpeechMaxChars = 60;

/// 把一条短信通知压成适合播报的一两句话。
///
/// - 去掉链接、折叠空白/换行；
/// - 优先保留完整句子，最多 [maxChars] 个字；
/// - 超长时截断并加「…」，TTS 会自然停顿。
String smsSpeechText(String title, String text, {int maxChars = smsSpeechMaxChars}) {
  var body = text
      .replaceAll(RegExp(r'https?://\S+'), ' ')
      .replaceAll(RegExp(r'[ \t\r\n]+'), ' ')
      .trim();
  if (body.isEmpty) return title.trim().isEmpty ? '' : '短信，${title.trim()}';
  if (maxChars < 1) maxChars = 1;

  final sentences = body.split(RegExp(r'(?<=[。！？!?；;])'));
  final out = StringBuffer();
  for (final sentence in sentences) {
    final part = sentence.trim();
    if (part.isEmpty) continue;
    if (out.length + part.length <= maxChars) {
      out.write(part);
      continue;
    }
    if (out.isEmpty) {
      out.write(part.substring(0, maxChars > part.length ? part.length : maxChars));
    }
    break;
  }
  var spoken = out.toString().trim();
  if (spoken.isEmpty) spoken = body.substring(0, maxChars > body.length ? body.length : maxChars).trim();
  if (spoken.length < body.length) spoken = '$spoken…';
  final sender = title.trim();
  return sender.isEmpty ? '短信：$spoken' : '短信，$sender：$spoken';
}
