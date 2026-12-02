// 在 App 进程内执行配方：每次调用都走 `dsh/yoyo_voice` 的 runTool，原生侧复用
// PhoneGatewayServer/McpServer 的工具分发，不开网络端口、不发 HTTP。
//
// 学习配方只含语义化工具；`close_app` 是内置规则自己的动作，先查包名再走已授权
// 的 Android Shell，学习配方不能使用它。

import 'dart:async';

import 'package:flutter/services.dart';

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
      } else {
        result = await _invokeTool(call.name, call.args);
      }
      if (!result.ok) {
        return VoiceRecipeExecution.failure(result.text, call: call.name);
      }
      if (result.text.trim().isNotEmpty) results.add(result.text.trim());
    }
    return VoiceRecipeExecution.success(results.isEmpty ? '完成' : results.last);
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
