// 「语音助手」回复的朗读：用手机系统 TTS 念出助手刚说的话。
//
// 语音场景要像真人说话，不能照着屏幕念长文：只取第一段、前两三句，最多约
// 200 字；Markdown、代码块、链接、列表一律去掉。音色由系统默认 TTS 引擎决定
// （设置 → 无障碍/语言 → 文字转语音，可装小艺/讯飞等语音包）。

import 'dart:async';

import 'package:shared_preferences/shared_preferences.dart';

import '../companion/companion_voice.dart';

/// 是否朗读语音助手的回复（默认开）。
const voiceAssistantTtsPrefKey = 'voiceAssistantTtsEnabled';

class VoiceAssistantTts {
  VoiceAssistantTts._();

  static final CompanionVoice _voice = CompanionVoice();
  static bool _ready = false;
  static int _lastAck = -1;
  static bool _streamStarted = false;

  /// 流式朗读：每一句念之前调用，第一句打断旧的，后面排队接着念。
  static Future<void> speakSentence(String sentence) async {
    final text = speechTextForReply(sentence);
    if (text.isEmpty) return;
    try {
      final prefs = await SharedPreferences.getInstance();
      if (!(prefs.getBool(voiceAssistantTtsPrefKey) ?? true)) return;
    } on Object {}
    if (!_ready) {
      _ready = await _voice.ready();
      if (!_ready) return;
    }
    final first = !_streamStarted;
    _streamStarted = true;
    await _voice.speak('va-${DateTime.now().microsecondsSinceEpoch}', text, flush: first);
  }

  /// 新一轮开始：下一句重新打断。
  static void beginStream() => _streamStarted = false;

  /// 收到指令时马上回一句，让老板知道听见了；每次换一个说法。
  static Future<void> speakAcknowledgment() async {
    // 执行指令的应答要短：两三个字，别念一串。
    const phrases = ['好嘞。', '收到。', '来了。', '就去。', '嗯，办着。', '好，稍等。', '行。', '好。'];
    var index = _lastAck;
    while (phrases.length > 1 && index == _lastAck) {
      index = DateTime.now().microsecondsSinceEpoch % phrases.length;
    }
    _lastAck = index;
    await speakReply(phrases[index]);
  }

  /// 念一句助手回复；[raw] 是聊天里的 Markdown 原文。
  static Future<void> speakReply(String? raw) async {
    final text = speechTextForReply(raw ?? '');
    if (text.isEmpty) return;
    try {
      final prefs = await SharedPreferences.getInstance();
      if (!(prefs.getBool(voiceAssistantTtsPrefKey) ?? true)) return;
    } on Object {
      // 读不到偏好就按默认（开）处理。
    }
    if (!_ready) {
      _ready = await _voice.ready();
      if (!_ready) return;
    }
    await _voice.speak('va-${DateTime.now().millisecondsSinceEpoch}', text, flush: true);
  }

  static Future<void> stop() => _voice.stop();
}

/// 把助手回复原文变成适合朗读的一两句话；没有可念的内容时返回空串。
String speechTextForReply(String raw) {
  var text = raw.replaceAll(RegExp(r'```[\s\S]*?```'), ' '); // code blocks
  text = text.replaceAll(RegExp(r'`[^`\n]*`'), ' '); // inline code
  text = text.replaceAll(RegExp(r'!\[[^\]]*\]\([^)]*\)'), ' '); // images
  text = text.replaceAllMapped(RegExp(r'\[([^\]]*)\]\([^)]*\)'), (m) => m.group(1) ?? ' ');
  text = text.replaceAll(RegExp(r'https?://\S+'), ' ');
  text = text.replaceAll(RegExp(r'^\s{0,3}#{1,6}\s*', multiLine: true), '');
  text = text.replaceAll(RegExp(r'^\s*[-*+]\s+', multiLine: true), '');
  text = text.replaceAll(RegExp(r'^\s*\d+[.)]\s+', multiLine: true), '');
  text = text.replaceAll(RegExp(r'^\s*>\s?', multiLine: true), '');
  text = text.replaceAll(RegExp(r'[*_~]{1,3}'), '');
  text = text.replaceAll(RegExp(r'\|'), ' ');
  text = text.replaceAll(RegExp(r'[ \t]+'), ' ').replaceAll(RegExp(r'\n{2,}'), '\n').trim();

  // 只念第一段；第一段还长就再截前两三句。
  final firstParagraph = text.split(RegExp(r'\n\s*\n')).firstWhere(
        (p) => p.trim().isNotEmpty,
        orElse: () => '',
      );
  var spoken = firstParagraph.split('\n').first.trim();
  if (spoken.isEmpty) return '';

  const maxChars = 200;
  if (spoken.length > maxChars) {
    final cut = spoken.substring(0, maxChars);
    final end = cut.lastIndexOf(RegExp(r'[。！？!?；;]'));
    spoken = (end >= 60 ? cut.substring(0, end + 1) : cut).trim();
  }
  return spoken;
}
