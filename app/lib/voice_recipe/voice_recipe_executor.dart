// 在 App 进程内执行配方：每次调用都走 `dsh/yoyo_voice` 的 runTool，原生侧复用
// PhoneGatewayServer/McpServer 的工具分发，不开网络端口、不发 HTTP。
//
// 学习配方只含语义化工具；`close_app` 是内置规则自己的动作，先查包名再走已授权
// 的 Android Shell，学习配方不能使用它。

import 'dart:async';

import 'package:flutter/services.dart';

import 'byd_remote.dart';
import 'voice_recipe.dart';

class VoiceToolResult {
  const VoiceToolResult({required this.ok, required this.text});

  final bool ok;
  final String text;
}

class VoiceRecipeExecution {
  const VoiceRecipeExecution({required this.ok, required this.text, this.failedCall});

  final bool ok;
  final String text;
  final String? failedCall;

  static VoiceRecipeExecution success(String text) => VoiceRecipeExecution(ok: true, text: text);

  static VoiceRecipeExecution failure(String text, {String? call}) =>
      VoiceRecipeExecution(ok: false, text: text, failedCall: call);
}

class VoiceRecipeExecutor {
  VoiceRecipeExecutor({MethodChannel channel = const MethodChannel('dsh/yoyo_voice')}) : _channel = channel;

  final MethodChannel _channel;

  Future<VoiceRecipeExecution> execute(List<VoiceRecipeCall> calls) async {
    final results = <String>[];
    for (final call in calls) {
      final VoiceToolResult result;
      if (call.name == 'close_app') {
        result = await _closeApp(call.args['app']?.toString() ?? '');
      } else if (call.name == 'byd_cmd') {
        // 车辆命令本地直连服务器专用接口：跳过模型回合，车联网唤醒时间仍在。
        final remote = await bydRemoteCommand(
          call.args['action']?.toString() ?? '',
          value: call.args['value'],
        );
        result = VoiceToolResult(ok: remote.ok, text: remote.text);
      } else {
        result = await _invokeTool(call.name, call.args);
      }
      if (!result.ok) {
        return VoiceRecipeExecution.failure(result.text, call: call.name);
      }
      if (result.text.trim().isNotEmpty) results.add(result.text.trim());
    }
    // 荣耀等系统在“第一次打开某个应用”时会弹安全确认框；老板说过不用问，
    // 直接替他点“允许”（顺手勾上“今日不再提醒”），别让命令看起来没执行。
    final lastText = results.isEmpty ? '' : results.last;
    if (_needsSystemAllow(lastText)) {
      final allowed = await _allowSystemPrompt(lastText);
      if (allowed != null) return VoiceRecipeExecution.success(allowed);
    }
    return VoiceRecipeExecution.success(results.isEmpty ? '完成' : results.last);
  }

  static bool _needsSystemAllow(String text) =>
      text.contains('是否允许') || text.contains('未确认原处理应用位于前台');

  static String? _screenId(String text) =>
      RegExp(r'屏幕 (s\d+)').firstMatch(text)?.group(1);

  static int? _idOf(String text, String label) {
    final match = RegExp(r'\[(\d+)\] [^\n]*' + RegExp.escape(label)).firstMatch(text);
    return match == null ? null : int.tryParse(match.group(1)!);
  }

  /// 在系统安全确认框上点“允许”；返回给老板看的成功说明，失败返回 null。
  Future<String?> _allowSystemPrompt(String text) async {
    var current = text;
    var screen = _screenId(current);
    if (screen == null) {
      final redo = await _invokeTool('screen', const {});
      if (!redo.ok) return null;
      current = redo.text;
      screen = _screenId(current);
    }
    final allow = _idOf(current, '允许');
    if (screen == null || allow == null) return null;
    final remind = _idOf(current, '今日不再提醒');
    if (remind != null) await _invokeTool('tap', {'screen': screen, 'id': remind});
    final tapped = await _invokeTool('tap', {'screen': screen, 'id': allow});
    if (!tapped.ok) return null;
    return '已打开（系统确认框已自动点“允许”）';
  }

  Future<VoiceToolResult> _invokeTool(String name, Map<String, Object?> args) async {
    try {
      final value = await _channel
          .invokeMapMethod<String, Object?>('runTool', {'name': name, 'args': args})
          .timeout(const Duration(seconds: 125));
      if (value == null) return const VoiceToolResult(ok: false, text: '手机工具没有返回结果。');
      return VoiceToolResult(
        ok: value['ok'] == true,
        text: value['text']?.toString() ?? (value['ok'] == true ? '完成' : '手机工具失败。'),
      );
    } on TimeoutException {
      return const VoiceToolResult(ok: false, text: '手机工具执行超时。');
    } on MissingPluginException {
      return const VoiceToolResult(ok: false, text: 'App 原生语音通道未就绪。');
    } on PlatformException catch (error) {
      return VoiceToolResult(ok: false, text: error.message ?? '手机工具调用失败。');
    }
  }

  Future<VoiceToolResult> _closeApp(String app) async {
    if (app.trim().isEmpty) return const VoiceToolResult(ok: false, text: '没有说要关闭哪个应用。');
    final apps = await _invokeTool('apps', {'query': app});
    if (!apps.ok) return apps;
    final package = _packageOf(apps.text, app);
    if (package == null) return VoiceToolResult(ok: false, text: '没找到应用「$app」。');
    final shell = await _invokeTool('android_shell', {'command': 'am force-stop $package'});
    if (!shell.ok) return VoiceToolResult(ok: false, text: shell.text);
    return VoiceToolResult(ok: true, text: '已请求关闭 $app（$package）。');
  }

  /// `apps` 的结果每行是「名称 · 包名」；优先精确名称，其次第一个匹配。
  static String? _packageOf(String output, String app) {
    String? first;
    for (final line in output.split('\n')) {
      final split = line.split(' · ');
      if (split.length < 2) continue;
      final name = split[split.length - 2].trim();
      final package = split.last.trim();
      if (!RegExp(r'^[A-Za-z0-9_.]+$').hasMatch(package)) continue;
      first ??= package;
      if (name == app) return package;
    }
    return first;
  }
}
