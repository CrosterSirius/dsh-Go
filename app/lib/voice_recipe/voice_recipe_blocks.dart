// 从聊天回复里取 ```dsh-recipe 代码块。块本身在 Markdown 渲染时隐藏，
// 这里只负责解析和学习；任何一条 tap/type/tap_xy/scroll 都拒绝。

import 'dart:convert';

import 'voice_recipe.dart';

class LearnedVoiceRecipe {
  const LearnedVoiceRecipe({this.recipe, required this.foundBlock, this.error});

  final VoiceRecipe? recipe;
  final bool foundBlock;
  final String? error;
}

/// 最后一个 ```dsh-recipe 围栏的内容；没有时 null。
String? extractVoiceRecipeBlock(String markdown) {
  final lines = markdown.replaceAll('\r\n', '\n').split('\n');
  String? last;
  for (var i = 0; i < lines.length; i++) {
    final opening = RegExp(r'^ {0,3}(`{3,}|~{3,})[ \t]*dsh-recipe[ \t]*$', caseSensitive: false).firstMatch(lines[i]);
    if (opening == null) continue;
    final fence = opening.group(1)!;
    final body = StringBuffer();
    i++;
    while (i < lines.length && !_closesFence(lines[i], fence)) {
      if (body.isNotEmpty) body.write('\n');
      body.write(lines[i]);
      i++;
    }
    last = body.toString();
  }
  return last;
}

bool _closesFence(String line, String fence) {
  final trimmed = line.trim();
  if (trimmed.length < fence.length) return false;
  final char = fence.codeUnitAt(0);
  for (var i = 0; i < trimmed.length; i++) {
    if (trimmed.codeUnitAt(i) != char) return false;
  }
  return true;
}

/// 把回复里的块变成可存储的规则。`text` 是本次实际听到的话：
/// 模型回写的 text 若归一化后不同，以听到的为准，保证“同一句话”能命中。
LearnedVoiceRecipe parseLearnedVoiceRecipe(String markdown, String text, {int? now}) {
  final block = extractVoiceRecipeBlock(markdown);
  if (block == null) return const LearnedVoiceRecipe(foundBlock: false);
  final Object? json;
  try {
    json = jsonDecode(block);
  } on FormatException {
    return const LearnedVoiceRecipe(foundBlock: true, error: '配方不是有效 JSON。');
  }
  final parsed = VoiceRecipe.tryParse(json);
  if (parsed == null) {
    return const LearnedVoiceRecipe(
      foundBlock: true,
      error: '这条指令带参数或依赖当前屏幕，不学习；以后仍交给服务器执行。',
    );
  }
  final spoken = text.trim();
  // 参数化模板（v2）要保留占位符模板本身，不能被这次说的具体人名/内容覆盖。
  final useSpoken = !parsed.parametric &&
      spoken.isNotEmpty &&
      normalizeVoiceText(parsed.text) != normalizeVoiceText(spoken);
  return LearnedVoiceRecipe(
    foundBlock: true,
    recipe: VoiceRecipe(
      text: useSpoken ? spoken : parsed.text,
      calls: parsed.calls,
      updatedAt: now ?? DateTime.now().millisecondsSinceEpoch ~/ 1000,
    ),
  );
}
