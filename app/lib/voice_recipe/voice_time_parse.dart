// 中文时间/时长的本地解析：参数化模板里 {time} 捕获到的原话在这里转成工具参数。
// 与内置规则共用同一套规则，免得“定七点闹钟”本地认、模板却不认。

final _clockTime = RegExp(
  r'(凌晨|早上|上午|中午|下午|傍晚|晚上)?\s*'
  r'(\d{1,2}|[零〇一二两三四五六七八九十]{1,3})\s*'
  r'(?:点|时|:)\s*'
  r'(半|一刻|三刻|\d{1,2}|[零〇一二两三四五六七八九十]{1,3})?\s*分?',
);

/// “七点半”“下午三点二十”“7:30” → (时, 分)；解析不了返回 null。
(int, int)? parseVoiceClock(String text) {
  final match = _clockTime.firstMatch(text);
  if (match == null) return null;
  var hour = _chineseNumber(match.group(2)!);
  if (hour == null || hour > 23) return null;
  final marker = match.group(1);
  final minuteRaw = match.group(3);
  var minute = 0;
  if (minuteRaw == '半') {
    minute = 30;
  } else if (minuteRaw == '一刻') {
    minute = 15;
  } else if (minuteRaw == '三刻') {
    minute = 45;
  } else if (minuteRaw != null) {
    final parsed = _chineseNumber(minuteRaw);
    if (parsed == null || parsed > 59) return null;
    minute = parsed;
  }
  if (minuteRaw == null && match.group(0)!.contains(':')) return null;
  final pm = marker == '下午' || marker == '傍晚' || marker == '晚上';
  final noon = marker == '中午';
  final am = marker == '凌晨' || marker == '早上' || marker == '上午';
  if (pm && hour < 12) hour += 12;
  if (noon && hour < 11) hour += 12;
  if (am && hour == 12) hour = 0;
  return (hour, minute);
}

/// “十分钟”“半个小时”“一小时二十分” → 秒；解析不了返回 null。
int? parseVoiceDurationSeconds(String text) {
  final match = RegExp(r'(\d{1,6}|[零〇一二两三四五六七八九十百半]{1,5})\s*(个)?\s*(小时|钟头|分钟|分|秒)')
      .firstMatch(text);
  if (match == null) return null;
  final raw = match.group(1)!;
  final unit = match.group(3)!;
  final value = raw == '半' ? 0.5 : _chineseNumber(raw)?.toDouble();
  if (value == null) return null;
  return switch (unit) {
    '小时' || '钟头' => (value * 3600).round(),
    '分钟' || '分' => (value * 60).round(),
    _ => value.round(),
  };
}

int? _chineseNumber(String raw) {
  final text = raw.trim();
  if (text.isEmpty) return null;
  final digits = int.tryParse(text);
  if (digits != null) return digits;
  const values = {'零': 0, '〇': 0, '一': 1, '二': 2, '两': 2, '三': 3, '四': 4, '五': 5, '六': 6, '七': 7, '八': 8, '九': 9};
  if (text == '十') return 10;
  if (text == '半') return 0;
  if (text.contains('十')) {
    final parts = text.split('十');
    if (parts.length != 2) return null;
    final tens = parts[0].isEmpty ? 1 : values[parts[0]];
    final ones = parts[1].isEmpty ? 0 : values[parts[1]];
    if (tens == null || ones == null) return null;
    return tens * 10 + ones;
  }
  if (text.length == 1) return values[text];
  return null;
}
