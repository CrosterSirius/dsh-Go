// 语音指令的本地配方：模型只认文本、顺序调用和更新时间。
//
// 学习到的配方只收“无参数或参数稳定”的语义化调用：打开应用、按键、打开固定
// 设置页。发消息、搜索、输入内容、导航、闹钟、日历、通知这些带人名/号码/文本/
// 时间参数的调用一律不学，固定交给服务器执行。坐标点按、输入文字和滚动同样拒绝，
// 避免把一次偶然的界面状态当成可重复的路线。这里不依赖 Flutter，便于纯 Dart 单测。

import 'dart:convert';

import 'voice_time_parse.dart';

/// 配方文件与单条配方的版本。
const int voiceRecipeVersion = 1;

/// 学习配方允许的工具（手机工具名，或设置页别名）。
const Set<String> learnableVoiceTools = {'open', 'intent', 'key', 'settings'};

/// 每个可学习工具允许的参数键。多出来的参数说明这条命令带了会变的内容
/// （人名、号码、文本、时间、目的地……），不学习。
const Map<String, Set<String>> learnableVoiceArgs = {
  'open': {'app'},
  'key': {'key'},
  'settings': {'page', 'app'},
  'intent': {'kind', 'page', 'app'},
};

/// `intent` 里只有设置页是稳定参数；其余 kind 都带时间/号码/文本/目的地。
const Set<String> stableIntentKinds = {'settings'};

/// `key` 的稳定取值。
const Set<String> stableVoiceKeys = {'home', 'back', 'recents', 'notifications'};

/// 依赖当次屏幕、不能学习的工具。也用来拒绝包含它们的旧配方。
const Set<String> rejectedVoiceTools = {'tap', 'type', 'tap_xy', 'scroll'};

/// 参数化模板（v2）允许的工具：微信发送 + 系统意图（电话/短信/导航/闹钟/计时器）。
const Set<String> parametricVoiceTools = {'wechat_send', 'intent'};

/// 参数化模板里占位符的名字和最大长度；超长说明识别错了，不本地执行。
const Map<String, int> parametricSlotMax = {
  'name': 20,
  'text': 200,
  'number': 25,
  'destination': 40,
  'place': 40,
  'time': 20,
};

/// 允许参数化学习的系统意图及其参数。
const Map<String, Set<String>> parametricIntentArgs = {
  'dial': {'kind', 'number'},
  'sms_draft': {'kind', 'number', 'text'},
  'navigate': {'kind', 'destination'},
  'alarm': {'kind', 'time'},
  'timer': {'kind', 'time'},
};

/// `{name}` 这样的占位符。
final RegExp voiceRecipeSlot = RegExp(r'\{([A-Za-z][A-Za-z0-9_]*)\}');

bool isParametricVoiceText(String text) => voiceRecipeSlot.hasMatch(text);

List<String> voiceRecipeSlots(String text) =>
    [for (final m in voiceRecipeSlot.allMatches(text)) m.group(1)!];

/// v2 模板的合法性：单步、白名单工具、占位符有字面锚点、参数只引用声明的占位符。
bool isValidParametricRecipe(String text, List<VoiceRecipeCall> calls) {
  if (calls.length != 1) return false;
  final call = calls.first;
  final slots = voiceRecipeSlots(text).toSet();
  if (slots.isEmpty || slots.length > 3) return false;
  if (!slots.every(parametricSlotMax.containsKey)) return false;
  final literal = text.replaceAll(voiceRecipeSlot, '').replaceAll(RegExp(r'\s+'), '');
  if (literal.length < 2) return false;
  final used = <String>{};
  if (call.name == 'wechat_send') {
    const allowed = {'name', 'text', 'pinyin'};
    if (!call.args.keys.every(allowed.contains)) return false;
    if (!call.args.containsKey('name') || !call.args.containsKey('text')) return false;
  } else if (call.name == 'intent') {
    final kind = call.args['kind'];
    if (kind is! String) return false;
    final allowed = parametricIntentArgs[kind];
    if (allowed == null) return false;
    if (!call.args.keys.every(allowed.contains)) return false;
    for (final required in allowed) {
      if (!call.args.containsKey(required)) return false;
    }
  } else {
    return false;
  }
  for (final entry in call.args.entries) {
    final value = entry.value;
    if (value is! String) return false;
    if (entry.key == 'kind') continue;
    final refs = voiceRecipeSlots(value);
    if (refs.length > 1) return false;
    if (refs.isNotEmpty) {
      if (!slots.contains(refs.first)) return false;
      used.add(refs.first);
    }
  }
  return used.containsAll(slots);
}

/// 把一条参数化模板和识别文本匹配，生成可执行的固定配方；不匹配返回 null。
VoiceRecipe? matchParametricRecipe(VoiceRecipe rule, String normalizedText) {
  if (!rule.parametric) return null;
  final buffer = StringBuffer('^');
  var last = 0;
  for (final m in voiceRecipeSlot.allMatches(rule.text)) {
    buffer.write(RegExp.escape(rule.text.substring(last, m.start)));
    final max = parametricSlotMax[m.group(1)!] ?? 100;
    buffer.write('(.{1,$max}?)');
    last = m.end;
  }
  buffer.write(RegExp.escape(rule.text.substring(last)));
  buffer.write(r'$');
  final RegExp pattern;
  try {
    pattern = RegExp(buffer.toString());
  } on FormatException {
    return null;
  }
  final found = pattern.firstMatch(normalizedText);
  if (found == null) return null;
  final captured = <String, String>{};
  for (var i = 0; i < voiceRecipeSlots(rule.text).length; i++) {
    final value = found.group(i + 1)?.trim() ?? '';
    if (value.isEmpty) return null;
    captured[voiceRecipeSlots(rule.text)[i]] = value;
  }
  String fill(String value) {
    var out = value;
    for (final entry in captured.entries) {
      out = out.replaceAll('{${entry.key}}', entry.value);
    }
    return out;
  }

  final calls = <VoiceRecipeCall>[];
  for (final call in rule.calls) {
    final args = <String, Object?>{
      for (final entry in call.args.entries)
        entry.key: entry.value is String ? fill(entry.value as String) : entry.value,
    };
    if (call.name == 'intent') {
      final kind = args['kind']?.toString();
      final time = args['time'];
      if (kind == 'alarm' || kind == 'timer') {
        if (time is! String) return null;
        if (kind == 'alarm') {
          final clock = parseVoiceClock(time);
          if (clock == null) return null;
          args['hour'] = clock.$1;
          args['minute'] = clock.$2;
        } else {
          final seconds = parseVoiceDurationSeconds(time);
          if (seconds == null || seconds < 1 || seconds > 86400) return null;
          args['seconds'] = seconds;
        }
        args.remove('time');
      }
    }
    calls.add(VoiceRecipeCall(call.name, args));
  }
  return VoiceRecipe(text: normalizedText, calls: List.unmodifiable(calls), updatedAt: rule.updatedAt);
}

const int _maxTextLength = 500;
const int _maxCalls = 20;
const int _maxArgsBytes = 8192;

/// 去首尾空白和标点，并把连续空白并成一个空格。
///
/// 语音识别会自己加句号、逗号或问号；同一个意思的两种写法要落到同一个键上。
String normalizeVoiceText(String raw) {
  var text = raw.trim();
  const edge =
      r'[\s，。！？、,.!?;；:：…~～\-—–·「」『』“”"'
      r"'‘’（）()【】\[\]<>《》]";
  text = text.replaceFirst(RegExp('^$edge+'), '');
  text = text.replaceFirst(RegExp('$edge+\$'), '');
  text = text.replaceAll(RegExp(r'\s+'), ' ').trim();
  return text;
}

/// 配方里的一次工具调用。
class VoiceRecipeCall {
  const VoiceRecipeCall(this.name, [this.args = const {}]);

  factory VoiceRecipeCall.fromJson(Object? value) {
    if (value is! Map) throw const FormatException('call');
    final name = value['name'];
    if (name is! String || name.trim().isEmpty) throw const FormatException('call.name');
    final rawArgs = value['args'];
    if (rawArgs != null && rawArgs is! Map) throw const FormatException('call.args');
    final args = <String, Object?>{};
    if (rawArgs is Map) {
      for (final entry in rawArgs.entries) {
        if (entry.key is! String) throw const FormatException('call.args.key');
        final encoded = jsonEncode(entry.value);
        if (encoded.length > _maxArgsBytes) throw const FormatException('call.args.large');
        args[entry.key as String] = entry.value;
      }
    }
    return VoiceRecipeCall(name, Map.unmodifiable(args));
  }

  final String name;
  final Map<String, Object?> args;

  Map<String, Object?> toJson() => {'name': name, 'args': args};
}

/// Whether one call is safe to replay from a learned rule. The rule is keyed by
/// the exact spoken text, but a parameterized call would still be one lucky
/// screen away from the wrong message/phone number; only calls whose arguments
/// are a fixed part of the command are learned.
bool isStableVoiceCall(VoiceRecipeCall call) {
  final allowed = learnableVoiceArgs[call.name];
  if (allowed == null) return false;
  if (!call.args.keys.every(allowed.contains)) return false;
  switch (call.name) {
    case 'open':
      final app = call.args['app'];
      return app is String && app.trim().isNotEmpty;
    case 'key':
      final key = call.args['key'];
      return key is String && stableVoiceKeys.contains(key);
    case 'settings':
      final page = call.args['page'];
      return page is String && page.trim().isNotEmpty;
    case 'intent':
      final kind = call.args['kind'];
      final page = call.args['page'];
      return kind is String && stableIntentKinds.contains(kind) && page is String && page.trim().isNotEmpty;
    default:
      return false;
  }
}

/// 一条可执行的语音配方。
class VoiceRecipe {
  const VoiceRecipe({required this.text, required this.calls, required this.updatedAt});

  /// 原始识别文本；展示和回放都用它，匹配用 [key]。
  final String text;
  final List<VoiceRecipeCall> calls;

  /// Unix 秒；同步时较新的覆盖较旧的。
  final int updatedAt;

  String get key => normalizeVoiceText(text);

  bool get parametric => isParametricVoiceText(text);

  Map<String, Object?> toJson() => {
    'version': voiceRecipeVersion,
    'text': text,
    'calls': [for (final call in calls) call.toJson()],
    'updatedAt': updatedAt,
  };

  /// 从模型或备份里的一条 JSON 解析；不可学习或字段不完整时返回 null。
  static VoiceRecipe? tryParse(Object? value) {
    if (value is String) {
      try {
        value = jsonDecode(value);
      } on FormatException {
        return null;
      }
    }
    if (value is! Map) return null;
    final version = value['version'];
    if (version != voiceRecipeVersion && version != 2) return null;
    final text = value['text'];
    if (text is! String) return null;
    final trimmed = text.trim();
    if (trimmed.isEmpty || trimmed.length > _maxTextLength) return null;
    final updatedAt = value['updatedAt'];
    if (updatedAt is! int || updatedAt < 0) return null;
    final rawCalls = value['calls'];
    if (rawCalls is! List || rawCalls.isEmpty || rawCalls.length > _maxCalls) return null;
    final calls = <VoiceRecipeCall>[];
    for (final raw in rawCalls) {
      final VoiceRecipeCall call;
      try {
        call = VoiceRecipeCall.fromJson(raw);
      } on FormatException {
        return null;
      }
      calls.add(call);
    }
    if (version == 2) {
      if (!isValidParametricRecipe(trimmed, calls)) return null;
    } else {
      for (final call in calls) {
        if (!isStableVoiceCall(call)) return null;
      }
    }
    return VoiceRecipe(text: trimmed, calls: List.unmodifiable(calls), updatedAt: updatedAt);
  }
}

/// 一条配方及其来源（学习来的规则执行失败时要删除，内置规则不删）。
class VoiceRecipeMatch {
  const VoiceRecipeMatch(this.recipe, {required this.learned, this.learnKey});

  final VoiceRecipe recipe;
  final bool learned;

  /// 参数化模板命中时，原始模板的存储键（执行失败要删的是这条模板，不是识别文本）。
  final String? learnKey;

  String get key => learnKey ?? recipe.key;
  bool get parametric => learnKey != null;
}

/// 所有规则的集合；键是归一化文本。
class VoiceRecipeBook {
  VoiceRecipeBook([Iterable<VoiceRecipe> rules = const []]) : _rules = {for (final rule in rules) rule.key: rule};

  /// 参数化模板，按更新时间和长度排序（长的更具体，先试）。
  List<VoiceRecipe> get parametricRules => _rules.values
      .where((rule) => rule.parametric)
      .toList()
    ..sort((a, b) {
      final byLength = b.text.length.compareTo(a.text.length);
      return byLength != 0 ? byLength : b.updatedAt.compareTo(a.updatedAt);
    });

  /// 识别文本命中任何参数化模板时返回可执行配方。
  VoiceRecipeMatch? matchParametric(String normalizedText) {
    for (final rule in parametricRules) {
      final concrete = matchParametricRecipe(rule, normalizedText);
      if (concrete != null) {
        return VoiceRecipeMatch(concrete, learned: true, learnKey: rule.key);
      }
    }
    return null;
  }

  factory VoiceRecipeBook.fromJson(Object? value) {
    if (value is String) {
      try {
        value = jsonDecode(value);
      } on FormatException {
        return VoiceRecipeBook();
      }
    }
    Object? rawRules;
    if (value is List) {
      rawRules = value;
    } else if (value is Map && value['rules'] is List) {
      rawRules = value['rules'];
    } else if (value is Map && value['calls'] is List) {
      // 单条规则（早期/手工写的备份）。
      rawRules = [value];
    } else if (value is Map) {
      // 以文本为键的备份。
      rawRules = value.values.whereType<Map<Object?, Object?>>().toList();
    } else {
      return VoiceRecipeBook();
    }
    final rules = <VoiceRecipe>[];
    for (final raw in rawRules as List) {
      final rule = VoiceRecipe.tryParse(raw);
      if (rule != null) rules.add(rule);
    }
    return VoiceRecipeBook(rules);
  }

  final Map<String, VoiceRecipe> _rules;

  bool get isEmpty => _rules.isEmpty;

  int get length => _rules.length;

  Iterable<VoiceRecipe> get rules => _rules.values;

  VoiceRecipe? operator [](String key) => _rules[normalizeVoiceText(key)];

  /// 新学的规则覆盖同文本的旧规则。
  VoiceRecipeBook upsert(VoiceRecipe rule) {
    final next = Map<String, VoiceRecipe>.of(_rules)..[rule.key] = rule;
    return VoiceRecipeBook(next.values);
  }

  VoiceRecipeBook removeKey(String key) {
    final next = Map<String, VoiceRecipe>.of(_rules)..remove(normalizeVoiceText(key));
    return VoiceRecipeBook(next.values);
  }

  Map<String, Object?> toJson() => {
    'version': voiceRecipeVersion,
    'rules': [for (final rule in _rules.values) rule.toJson()],
  };

  String encode() => jsonEncode(toJson());
}

/// 本地与远端合并的结果；[changed] 表示本地书需要保存并可能上传。
class VoiceRecipeMerge {
  const VoiceRecipeMerge(this.book, {required this.changed});

  final VoiceRecipeBook book;
  final bool changed;
}

/// 逐条按 `updatedAt` 合并；同一时间以本地为准。
VoiceRecipeMerge mergeVoiceRecipeBooks(VoiceRecipeBook local, VoiceRecipeBook remote) {
  final merged = <String, VoiceRecipe>{};
  for (final rule in local.rules) {
    merged[rule.key] = rule;
  }
  var changed = false;
  for (final rule in remote.rules) {
    final current = merged[rule.key];
    if (current == null || rule.updatedAt > current.updatedAt) {
      merged[rule.key] = rule;
      changed = true;
    }
  }
  return VoiceRecipeMerge(VoiceRecipeBook(merged.values), changed: changed);
}
