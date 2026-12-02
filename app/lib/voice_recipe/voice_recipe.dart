// 语音指令的本地配方：模型只认文本、顺序调用和更新时间。
//
// 学习到的配方只允许语义化工具（打开、意图、按键、通知、设置页）；坐标点按、
// 输入文字和滚动这些依赖当次屏幕的动作一律拒绝，避免把一次偶然的界面状态当成
// 可重复的路线。这里不依赖 Flutter，便于在纯 Dart 里单测。

import 'dart:convert';

/// 配方文件与单条配方的版本。
const int voiceRecipeVersion = 1;

/// 学习配方允许的工具（手机工具名，或设置页别名）。
const Set<String> learnableVoiceTools = {'open', 'intent', 'key', 'notify', 'settings'};

/// 依赖当次屏幕、不能学习的工具。也用来拒绝包含它们的旧配方。
const Set<String> rejectedVoiceTools = {'tap', 'type', 'tap_xy', 'scroll'};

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

/// 一条可执行的语音配方。
class VoiceRecipe {
  const VoiceRecipe({required this.text, required this.calls, required this.updatedAt});

  /// 原始识别文本；展示和回放都用它，匹配用 [key]。
  final String text;
  final List<VoiceRecipeCall> calls;

  /// Unix 秒；同步时较新的覆盖较旧的。
  final int updatedAt;

  String get key => normalizeVoiceText(text);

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
    if (value['version'] != voiceRecipeVersion) return null;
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
      if (rejectedVoiceTools.contains(call.name) || !learnableVoiceTools.contains(call.name)) return null;
      calls.add(call);
    }
    return VoiceRecipe(text: trimmed, calls: List.unmodifiable(calls), updatedAt: updatedAt);
  }
}

/// 一条配方及其来源（学习来的规则执行失败时要删除，内置规则不删）。
class VoiceRecipeMatch {
  const VoiceRecipeMatch(this.recipe, {required this.learned});

  final VoiceRecipe recipe;
  final bool learned;

  String get key => recipe.key;
}

/// 所有规则的集合；键是归一化文本。
class VoiceRecipeBook {
  VoiceRecipeBook([Iterable<VoiceRecipe> rules = const []]) : _rules = {for (final rule in rules) rule.key: rule};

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
