// 内置语音指令：常见说法直接落到固定的语义化工具调用，不经过模型。
//
// 这里只做“中文关键词 + 简单参数抽取”。抽取不了的（例如通讯录里的人名、含糊的
// 时间）不猜，交给固定会话学习；猜错一次比多问一句更贵。

import 'voice_recipe.dart';

/// 内置规则批次。调用名沿用手机工具名；`close_app` 是本文件私有的内置动作，
/// 学习配方永远不能使用它。
VoiceRecipeMatch? matchBuiltinVoiceRecipe(String normalized) {
  // 有人会先说一声“悠悠”再下指令，那两个字不是命令的一部分。
  var text = normalizeVoiceText(normalized);
  text = normalizeVoiceText(text.replaceFirst(RegExp(r'^(?:悠悠|小悠|YOYO|yoyo)[，,。！!、]?\s*'), ''));
  if (text.isEmpty) return null;

  VoiceRecipe? recipe;
  recipe =
      _settings(text) ??
      _keys(text) ??
      _alarm(text) ??
      _timer(text) ??
      _calendar(text) ??
      _dial(text) ??
      _sms(text) ??
      _navigate(text) ??
      _closeApp(text) ??
      _openApp(text);
  if (recipe == null) return null;
  return VoiceRecipeMatch(recipe, learned: false);
}

VoiceRecipe _recipe(String text, List<VoiceRecipeCall> calls) =>
    VoiceRecipe(text: text, calls: List.unmodifiable(calls), updatedAt: 0);

VoiceRecipeCall _call(String name, [Map<String, Object?> args = const {}]) => VoiceRecipeCall(name, args);

String _stripLead(String text) => text.replaceFirst(RegExp(r'^(?:请|麻烦|帮我|帮忙|给我|我要|我想|能不能|可以)?\s*'), '').trim();

bool _sameWord(String a, String b) => a.toLowerCase() == b.toLowerCase();

String _stripTail(String text) => text.replaceFirst(RegExp(r'\s*(?:吧|啊|呀|呢|好吗|可以吗|谢谢)[。！？!?]*$'), '').trim();

String _stripAppWords(String text) => text
    .replaceFirst(RegExp(r'\s*(?:这个|那个)?\s*(?:app|App|APP|应用|软件)$'), '')
    .replaceAll(RegExp(r'^[「『“"]|[」』”"]$'), '')
    .trim();

/// 一句话里还有第二个动作：本地只做了一个动作就会静默丢掉后半句。
/// 这类复合命令交给服务器，别把「打开微信给张三发消息」当成打开一个叫
/// 「微信给张三发消息」的应用。
final _compositeTail = RegExp(r'(然后|再|并且|，|,|发消息|发短信|搜索|搜一下|输入|打字|导航|打电话|给.+发)');

/// 发微信：本地直接走 wechat_send，不再让服务器想一遍（语音指令里最常用的长延迟路径）。
VoiceRecipe? _wechatSend(String text) {
  if (!text.contains('微信')) return null;
  final candidates = <RegExp>[
    RegExp(r'^(?:发|发送)?(?:一条)?微信(?:消息)?给(.+?)[,，]?(?:说|告诉)?(.+)$'),
    RegExp(r'^给(.+?)(?:发|发送)(?:一条)?微信(?:消息)?[,，]?(?:说|告诉)?(.+)$'),
    RegExp(r'^微信(?:告诉|跟|和)?(.+?)[,，:：]?说(.+)$'),
  ];
  final variants = <String>[text];
  final stripped = _stripLead(text);
  if (stripped.isNotEmpty && stripped != text) variants.add(stripped);
  for (final variant in variants) {
  for (final pattern in candidates) {
    final match = pattern.firstMatch(variant);
    if (match == null) continue;
    final name = match.group(1)?.trim().replaceAll(RegExp(r'^[「『“\"]|[」』”\"]$'), '') ?? '';
    final message = (match.group(2) ?? '').trim();
    if (name.isEmpty || message.isEmpty) continue;
    if (name.length > 20 || message.length > 500) continue;
    if (name.contains('微信') || name.contains('发送')) continue;
    return _recipe(text, [
      _call('wechat_send', {'name': name, 'text': message}),
    ]);
  }
  }
  return null;
}

// ── 系统按键 ────────────────────────────────────────────────────────────────

VoiceRecipe? _keys(String text) {
  final compact = text.replaceAll(RegExp(r'\s+'), '');
  if (RegExp(r'^(?:回到?|返回)?(?:桌面|主屏幕|主页|home)$').hasMatch(compact) ||
      RegExp(r'^(?:回到?桌面|回主屏幕|回主页)$').hasMatch(compact)) {
    return _recipe(text, [
      _call('key', {'key': 'home'}),
    ]);
  }
  if (RegExp(r'^(?:返回|后退|回退|back)$').hasMatch(compact)) {
    return _recipe(text, [
      _call('key', {'key': 'back'}),
    ]);
  }
  if (RegExp(r'^(?:打开|查看|显示)?(?:最近任务|多任务|最近应用|recents)$').hasMatch(compact)) {
    return _recipe(text, [
      _call('key', {'key': 'recents'}),
    ]);
  }
  if (RegExp(r'^(?:打开|下拉|显示)?(?:通知栏|通知中心|状态栏)$').hasMatch(compact)) {
    return _recipe(text, [
      _call('key', {'key': 'notifications'}),
    ]);
  }
  return null;
}

// ── 系统设置页 ──────────────────────────────────────────────────────────────

const _settingsPages = <String, String>{
  'WLAN': 'wifi',
  'wifi': 'wifi',
  'WiFi': 'wifi',
  'Wifi': 'wifi',
  'WIFI': 'wifi',
  '无线网络': 'wifi',
  '无线局域网': 'wifi',
  '蓝牙': 'bluetooth',
  '移动网络': 'mobile_network',
  '移动数据': 'mobile_network',
  '数据网络': 'mobile_network',
  '流量': 'mobile_network',
  '飞行模式': 'airplane',
  '显示': 'display',
  '屏幕亮度': 'display',
  '亮度': 'display',
  '声音': 'sound',
  '音量': 'sound',
  '铃声': 'sound',
  '电池': 'battery',
  '电量': 'battery',
  '定位': 'location',
  '位置信息': 'location',
  'GPS': 'location',
  '日期': 'date',
  '时间': 'date',
  '语言': 'language',
  '输入法': 'language',
  '存储': 'storage',
  '空间': 'storage',
  'NFC': 'nfc',
};

VoiceRecipe? _settings(String text) {
  final compact = _stripTail(_stripLead(text)).replaceAll(RegExp(r'\s+'), '');
  // 「打开微信的通知设置」：应用单独处理，避免把微信当成设置页关键词。
  final notifications = RegExp(r'^(?:打开|进入|设置)?(.+?)(?:的)?(?:通知设置|通知权限|通知管理)$').firstMatch(compact);
  if (notifications != null) {
    final app = _stripAppWords(notifications.group(1)!);
    if (app.isNotEmpty && app != '设置') {
      return _recipe(text, [
        _call('intent', {'kind': 'settings', 'page': 'app_notifications', 'app': app}),
      ]);
    }
  }
  if (RegExp(r'^(?:打开|进入|去)?(?:系统)?设置(?:页|界面)?$').hasMatch(compact)) {
    return _recipe(text, [
      _call('intent', {'kind': 'settings', 'page': 'home'}),
    ]);
  }
  // 「打开 WiFi」「关闭蓝牙」这类直接说开关页；这里只负责把设置页打开，
  // 真正的开关仍由用户在系统页确认，语音不假装已经切换。
  final direct = RegExp(r'^(?:打开|进入|去|关闭|关掉)?(?:系统)?(.+?)(?:设置|开关)?$').firstMatch(compact);
  if (direct != null) {
    final words = direct.group(1)!;
    for (final entry in _settingsPages.entries) {
      if (_sameWord(words, entry.key)) {
        return _recipe(text, [
          _call('intent', {'kind': 'settings', 'page': entry.value}),
        ]);
      }
    }
  }
  final match = RegExp(r'^(?:打开|进入|去|设置|关闭|关掉)?(?:系统)?(.+?)(?:设置|设置页|设置界面|开关)$').firstMatch(compact);
  if (match == null) return null;
  final words = match.group(1)!;
  for (final entry in _settingsPages.entries) {
    if (_sameWord(words, entry.key) || words.toLowerCase().endsWith(entry.key.toLowerCase())) {
      return _recipe(text, [
        _call('intent', {'kind': 'settings', 'page': entry.value}),
      ]);
    }
  }
  return null;
}

// ── 闹钟 ────────────────────────────────────────────────────────────────────

final _clockTime = RegExp(
  r'(凌晨|早上|上午|中午|下午|傍晚|晚上)?\s*'
  r'(\d{1,2}|[零〇一二两三四五六七八九十]{1,3})\s*'
  r'(?:点|时|:)\s*'
  r'(半|一刻|三刻|\d{1,2}|[零〇一二两三四五六七八九十]{1,3})?\s*分?',
);

VoiceRecipe? _alarm(String text) {
  if (!text.contains('闹钟')) return null;
  final time = _parseClock(text);
  if (time == null) return null;
  final label = _stripTail(
    text.replaceAll(_clockTime, '').replaceAll(RegExp(r'(?:定|设|设置|创建|加|开|一个|个|的|闹钟|每天|明天|今天|早上|上午|下午|晚上|中午|凌晨)+'), ''),
  );
  return _recipe(text, [
    _call('intent', {'kind': 'alarm', 'hour': time.$1, 'minute': time.$2, if (label.isNotEmpty) 'message': label}),
  ]);
}

// ── 计时器 ──────────────────────────────────────────────────────────────────

VoiceRecipe? _timer(String text) {
  if (!RegExp(r'(?:计时器|倒计时|定时器|计时)').hasMatch(text)) return null;
  final seconds = _parseDurationSeconds(text);
  if (seconds == null || seconds < 1 || seconds > 86400) return null;
  return _recipe(text, [
    _call('intent', {'kind': 'timer', 'seconds': seconds}),
  ]);
}

// ── 日程 ────────────────────────────────────────────────────────────────────

const _calendarWords = ['日程', '会议', '开会', '约会', '见面', '聚餐', '面试', '看病', '看电影', '出发'];

VoiceRecipe? _calendar(String text) {
  final clock = _parseClock(text);
  if (clock == null) return null;
  if (!_calendarWords.any(text.contains)) return null;
  final day = _parseDayOffset(text);
  final begin = _composeBegin(day, clock);
  final title = _stripTail(
    text
        .replaceAll(_clockTime, '')
        .replaceAll(RegExp(r'(?:今天|明天|后天|大后天)'), '')
        .replaceAll(RegExp(r'^(?:请|麻烦|帮我|帮忙|给我|我要|我想)?\s*'), '')
        .replaceAll(RegExp(r'(?:添加|新建|创建|安排|定|设置|一个|个|的|日程|提醒我|提醒|在)+'), ''),
  );
  return _recipe(text, [
    _call('intent', {'kind': 'calendar', 'title': title.isEmpty ? '日程' : title, 'begin': begin}),
  ]);
}

// ── 电话 / 短信 / 导航 ─────────────────────────────────────────────────────

VoiceRecipe? _dial(String text) {
  final match = RegExp(r'^(?:请|帮我)?\s*(?:打电话给|打电话|拨打|呼叫|致电)\s*(.+)$').firstMatch(text);
  if (match == null) return null;
  final number = _phoneNumber(match.group(1)!);
  if (number == null) return null;
  return _recipe(text, [
    _call('intent', {'kind': 'dial', 'number': number}),
  ]);
}

VoiceRecipe? _sms(String text) {
  final match = RegExp(
    r'^(?:请|帮我)?\s*(?:给\s*(.+?)\s*)?发(?:个|条)?短信(?:给\s*(.+?))?(?:[,，:：]|\s)*(?:说|内容是|内容为|写着)?\s*(.*)$',
  ).firstMatch(text);
  if (match == null) return null;
  final number = _phoneNumber(match.group(1) ?? match.group(2) ?? '');
  final body = _stripTail(match.group(3) ?? '');
  if (number == null && body.isEmpty) return null;
  return _recipe(text, [
    _call('intent', {'kind': 'sms_draft', if (number != null) 'number': number, if (body.isNotEmpty) 'text': body}),
  ]);
}

VoiceRecipe? _navigate(String text) {
  final match = RegExp(r'^(?:请|帮我)?\s*(?:导航|带我去|开车去|怎么去|路线)(?:到|去)?\s*(.+)$').firstMatch(text);
  if (match == null) return null;
  final destination = _stripTail(match.group(1)!).replaceFirst(RegExp(r'^(?:到|去)\s*'), '');
  if (destination.isEmpty) return null;
  final mode = text.contains('走路') || text.contains('步行')
      ? 'walk'
      : text.contains('公交') || text.contains('地铁')
      ? 'transit'
      : text.contains('打车') || text.contains('骑车')
      ? 'ride'
      : 'drive';
  return _recipe(text, [
    _call('intent', {'kind': 'navigate', 'destination': destination, 'mode': mode}),
  ]);
}

// ── 打开 / 关闭应用 ─────────────────────────────────────────────────────────

VoiceRecipe? _openApp(String text) {
  final match = RegExp(r'^(?:请|帮我|帮忙)?\s*(?:打开|启动|运行|开启|进入|回到|切到|切换到)\s*(?:一下)?\s*(.+)$').firstMatch(text);
  if (match == null) return null;
  final app = _stripAppWords(match.group(1)!);
  if (app.isEmpty || app == '设置' || app.contains('闹钟') || app.contains('计时') || _compositeTail.hasMatch(app)) {
    return null;
  }
  return _recipe(text, [
    _call('open', {'app': app}),
  ]);
}

VoiceRecipe? _closeApp(String text) {
  final match = RegExp(r'^(?:请|帮我|帮忙)?\s*(?:关闭|退出|关掉|结束|杀掉)\s*(?:一下)?\s*(.+)$').firstMatch(text);
  if (match == null) return null;
  final app = _stripAppWords(match.group(1)!);
  if (app.isEmpty || app.contains('闹钟') || app.contains('计时') || app.contains('wifi') || app.contains('WiFi') ||
      _compositeTail.hasMatch(app)) {
    return null;
  }
  // 普通应用不能直接强制停止别的应用；执行器会先查包名，再用已授权的 Android
  // Shell 发 am force-stop。没有开启 Android Shell 时如实失败并降级给服务器。
  return _recipe(text, [
    _call('close_app', {'app': app}),
  ]);
}

// ── 抽取小工具 ─────────────────────────────────────────────────────────────

String? _phoneNumber(String raw) {
  final match = RegExp(r'[+＋]?[\d\s\-—－]{3,}').firstMatch(raw);
  if (match == null) return null;
  final digits = match.group(0)!.replaceAll(RegExp(r'[\s\-—－]'), '').replaceAll('＋', '+');
  final count = digits.replaceAll(RegExp(r'\D'), '').length;
  return count >= 3 ? digits : null;
}

int? _parseDurationSeconds(String text) {
  final match = RegExp(r'(\d{1,6}|[零〇一二两三四五六七八九十百半]{1,5})\s*(个)?\s*(小时|钟头|分钟|分|秒)').firstMatch(text);
  if (match == null) return null;
  final raw = match.group(1)!;
  final unit = match.group(3)!;
  final value = raw == '半' ? 0.5 : (_chineseNumber(raw)?.toDouble());
  if (value == null) return null;
  final seconds = switch (unit) {
    '小时' || '钟头' => (value * 3600).round(),
    '分钟' || '分' => (value * 60).round(),
    _ => value.round(),
  };
  return seconds;
}

int _parseDayOffset(String text) {
  if (text.contains('大后天')) return 3;
  if (text.contains('后天')) return 2;
  if (text.contains('明天')) return 1;
  return 0;
}

String _composeBegin(int dayOffset, (int, int) clock) {
  final now = DateTime.now();
  var day = DateTime(now.year, now.month, now.day).add(Duration(days: dayOffset));
  // 没有说明天，但时间已经过了：按下一次理解，避免创建昨天/今天的过去日程。
  if (dayOffset == 0 && (clock.$1 < now.hour || (clock.$1 == now.hour && clock.$2 <= now.minute))) {
    day = day.add(const Duration(days: 1));
  }
  String two(int value) => value.toString().padLeft(2, '0');
  return '${day.year}-${two(day.month)}-${two(day.day)}T${two(clock.$1)}:${two(clock.$2)}';
}

(int, int)? _parseClock(String text) {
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
  if (minuteRaw == null && match.group(0)!.contains(':')) {
    // "7:30"：冒号后没有数字不成立。
    return null;
  }
  final pm = marker == '下午' || marker == '傍晚' || marker == '晚上';
  final noon = marker == '中午';
  final am = marker == '凌晨' || marker == '早上' || marker == '上午';
  if (pm && hour < 12) hour += 12;
  if (noon && hour < 11) hour += 12;
  if (am && hour == 12) hour = 0;
  return (hour, minute);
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
  // "一二三" 这类逐位读法只在数字场景使用；这里不接受，避免把词语当数字。
  return null;
}
