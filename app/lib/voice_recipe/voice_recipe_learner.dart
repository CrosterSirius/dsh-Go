// 未命中内置/学习规则时，把原文发到「语音助手」的固定会话；只认该轮回复里的
// dsh-recipe 代码块。回复也会照常出现在聊天里（代码块由 Markdown 隐藏）。

import 'dart:async';

import 'package:dsh_client/dsh_client.dart';

import '../state/sessions_state.dart' show voiceAssistantSessionId;
import 'voice_recipe.dart';
import 'voice_recipe_blocks.dart';

class VoiceRecipeLearnResult {
  const VoiceRecipeLearnResult({this.recipe, this.error, this.foundBlock = false, this.answer});

  final VoiceRecipe? recipe;
  final String? error;
  final bool foundBlock;

  /// 这一轮助手的回复原文（用于语音朗读）；没有回复时为 null。
  final String? answer;
}

class VoiceRecipeLearner {
  VoiceRecipeLearner({this.timeout = const Duration(seconds: 180)});

  /// 固定会话：语音学习、语音指令产生的对话都只在语音助手里进行。
  static const String sessionId = voiceAssistantSessionId;

  final Duration timeout;

  /// 发送一条以「〔语音〕」开头的消息，并等这一轮的回复。
  /// [cancel] 完成时立即结束等待（面板的「停止」）。
  Future<VoiceRecipeLearnResult> request(
    DshClient client,
    String text, {
    Completer<void>? cancel,
    void Function(String sentence)? onSentence,
  }) async {
    final prompt = '〔语音〕$text';
    final baseline = Completer<int>();
    final done = Completer<VoiceRecipeLearnResult>();
    StreamSubscription<DshEvent>? subscription;
    Timer? timer;
    var cursor = -1;
    int? userSeq;
    String? requestId;
    var accepted = false;
    var promptSent = false;
    String? blockError;
    var lastAnswer = '';
    // 流式朗读：边生成边把完整句子交出去念，别等整段回复。
    var pendingSpeech = '';
    var spokenChars = 0;
    var speechDone = false;
    void emitSentence(String raw) {
      if (speechDone) return;
      final sentence = raw.trim();
      if (sentence.length < 2) return;
      spokenChars += sentence.length;
      if (spokenChars > 200) speechDone = true;
      onSentence?.call(sentence);
    }
    void onTextDelta(String delta) {
      if (speechDone || onSentence == null) return;
      pendingSpeech += delta;
      final fence = pendingSpeech.indexOf('```');
      if (fence >= 0) {
        pendingSpeech = pendingSpeech.substring(0, fence);
        speechDone = true; // 后面是配方代码块，不念
      }
      while (true) {
        final match = RegExp(r'[。！？!?；;\n]').firstMatch(pendingSpeech);
        if (match == null) break;
        final end = match.end;
        final sentence = pendingSpeech.substring(0, end);
        pendingSpeech = pendingSpeech.substring(end);
        emitSentence(sentence);
        if (speechDone) return;
      }
    }

    void finish(VoiceRecipeLearnResult result) {
      if (done.isCompleted) return;
      done.complete(result);
    }

    void inspectAnswer(String markdown) {
      final parsed = parseLearnedVoiceRecipe(markdown, text);
      if (!parsed.foundBlock) return;
      if (parsed.recipe == null) {
        blockError ??= parsed.error ?? '配方无效。';
        return;
      }
      accepted = true;
      finish(VoiceRecipeLearnResult(recipe: parsed.recipe, foundBlock: true, answer: lastAnswer));
    }

    bool inThisTurn(int seq) {
      final user = userSeq;
      return user != null && seq > user;
    }

    subscription = client
        .watch(
          sessionId,
          options: const WatchOptions(
            assistantStream: true,
            activate: false,
            includeHostEvents: false,
            includeConnectionEvents: false,
            turnWindow: TurnWindow(20, 1),
            maxMessages: 100,
          ),
        )
        .listen(
          (event) {
            if (done.isCompleted) return;
            if (event is SessionSnapshotEvent) {
              cursor = event.cursor;
              if (promptSent && userSeq == null) {
                for (final record in event.events.reversed) {
                  if (record is UserMessageEvent &&
                      record.isHumanPrompt &&
                      record.message.text == prompt) {
                    userSeq = record.seq;
                    break;
                  }
                }
              }
              if (!baseline.isCompleted) baseline.complete(cursor);
              return;
            }
            if (event is UserMessageEvent) {
              if (!event.isHumanPrompt) return;
              final matches =
                  (requestId != null && event.requestId == requestId) || event.message.text == prompt;
              if (matches) userSeq = event.seq;
              return;
            }
            if (event is AssistantMessageEvent) {
              if (!inThisTurn(event.seq)) return;
              lastAnswer = event.message.text;
              inspectAnswer(lastAnswer);
              return;
            }
            if (event is AssistantChunkEvent) {
              final chunk = event.chunk;
              if (chunk is TextDeltaChunk && promptSent && userSeq != null) {
                onTextDelta(chunk.text);
              }
              return;
            }
            if (event is TurnEndedEvent) {
              if (accepted || done.isCompleted) return;
              if (userSeq != null && event.seq > userSeq!) {
                finish(
                  blockError == null
                      ? VoiceRecipeLearnResult(foundBlock: false, error: '回复里没有 dsh-recipe。', answer: lastAnswer)
                      : VoiceRecipeLearnResult(foundBlock: true, error: blockError, answer: lastAnswer),
                );
              }
            }
          },
          onError: (Object error, StackTrace stack) {
            if (!baseline.isCompleted) baseline.completeError(error, stack);
            if (!done.isCompleted) done.completeError(error, stack);
          },
          cancelOnError: false,
        );

    timer = Timer(timeout, () => finish(VoiceRecipeLearnResult(error: '等回复超时。', answer: lastAnswer)));
    if (cancel != null) {
      unawaited(
        cancel.future.then((_) {
          finish(const VoiceRecipeLearnResult(error: '已停止。'));
          final sub = subscription;
          if (sub != null) unawaited(sub.cancel());
        }),
      );
    }

    try {
      cursor = await baseline.future.timeout(const Duration(seconds: 6), onTimeout: () => -1);
      requestId = await client.prompt(sessionId, prompt);
      promptSent = true;
      return await done.future;
    } on Object catch (error) {
      if (done.isCompleted) return await done.future;
      finish(VoiceRecipeLearnResult(error: _describe(error)));
      return await done.future;
    } finally {
      timer.cancel();
      unawaited(subscription.cancel());
    }
  }

  static String _describe(Object error) {
    final text = error.toString().replaceFirst(RegExp(r'^(?:DshRemoteException|Exception):\s*'), '');
    return text.length <= 160 ? text : '${text.substring(0, 160)}…';
  }
}
