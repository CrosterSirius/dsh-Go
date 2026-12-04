// 语音助手的固定入口：抽屉顶部（私人助理上面）那一行、两个固定会话不进列表、
// 点击后落到语音助手会话，以及语音学习/指令的固定会话就是它。
//
//   flutter test test/drawer/voice_assistant_entry_test.dart

import 'package:dsh_app/state/connection_state.dart';
import 'package:dsh_app/state/session_attention_state.dart';
import 'package:dsh_app/state/sessions_state.dart';
import 'package:dsh_app/state/workspaces_state.dart';
import 'package:dsh_app/ui/shell/drawer/private_assistant_row.dart';
import 'package:dsh_app/ui/shell/drawer/voice_assistant_row.dart';
import 'package:dsh_app/ui/shell/home_shell.dart';
import 'package:dsh_app/voice_recipe/voice_recipe_learner.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../shell/golden_harness.dart';
import '../workspace/support.dart';
import 'support.dart';

Future<void> _settle(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 450));
  await tester.pump(const Duration(milliseconds: 450));
}

void main() {
  setUp(() => SharedPreferences.setMockInitialValues({}));

  test('私人助理与语音助手两个固定会话都不进抽屉列表', () {
    // 服务端创建的固定会话 id，写错一位就会把语音对话落到别的会话。
    expect(voiceAssistantSessionId, 'session-d34d2e0c-436f-4555-97a2-3d9889eb3e85');
    // 默认配置（私人助理用内置固定会话）：两个固定会话都不在列表里。
    expect(isFixedDrawerSession(privateAssistantSessionId, assistantId: privateAssistantSessionId), isTrue);
    expect(isFixedDrawerSession(voiceAssistantSessionId, assistantId: privateAssistantSessionId), isTrue);
    expect(isFixedDrawerSession('session-ordinary', assistantId: privateAssistantSessionId), isFalse);
    // 私人助理入口被设为「不显示」时，它的会话回到列表里；语音助手始终有自己的入口。
    expect(isFixedDrawerSession(privateAssistantSessionId, assistantId: null), isFalse);
    expect(isFixedDrawerSession(voiceAssistantSessionId, assistantId: null), isTrue);
  });

  test('语音学习/语音指令产生的对话落在语音助手固定会话', () {
    expect(VoiceRecipeLearner.sessionId, voiceAssistantSessionId);
  });

  testWidgets('固定入口：语音助手在私人助理上面，点击选中语音助手会话', (tester) async {
    usePhoneSurface(tester);
    final host = FakeWorkspaceHost();
    host.seedSession('s1', '普通会话', sampleNow);
    host.seedSession(privateAssistantSessionId, '私人助理旧会话', sampleNow.subtract(const Duration(minutes: 1)));
    host.seedSession(voiceAssistantSessionId, '语音助手旧会话', sampleNow.subtract(const Duration(minutes: 2)));
    host.seedWorkspace('/root/projects/voice-assistant', title: 'voice-assistant');
    await tester.pumpWidget(
      goldenApp(
        brightness: Brightness.light,
        home: HomeShell(chatBuilder: (_) => const SizedBox.expand(), initiallyOpen: true),
        overrides: [
          ...workspaceOverrides(host, prefs: const WorkspacePrefs(loaded: true), current: null),
          pendingInteractionsProvider.overrideWith(() => FixedPending(const {})),
          unreadSessionIdsProvider.overrideWithValue(const {}),
        ],
      ),
    );
    await _settle(tester);
    final container = ProviderScope.containerOf(tester.element(find.byType(HomeShell)));
    final client = container.read(activeConnectionProvider).value!.client;
    addTearDown(client.close);

    // 两个固定会话都有自己的入口，但都不作为列表行出现。
    expect(find.byType(VoiceAssistantRow), findsOneWidget);
    expect(find.byType(PrivateAssistantRow), findsOneWidget);
    expect(find.text('普通会话'), findsOneWidget);
    expect(find.text('私人助理旧会话'), findsNothing);
    expect(find.text('语音助手旧会话'), findsNothing);

    // 顺序：语音助手在私人助理上面。
    final voice = tester.getTopLeft(find.byType(VoiceAssistantRow)).dy;
    final private = tester.getTopLeft(find.byType(PrivateAssistantRow)).dy;
    expect(voice, lessThan(private));

    // 点击固定入口：选中语音助手会话，然后关抽屉。
    expect(container.read(currentSessionProvider), isNull);
    await tester.tap(find.byType(VoiceAssistantRow));
    await _settle(tester);
    expect(container.read(currentSessionProvider), voiceAssistantSessionId);
  });
}
