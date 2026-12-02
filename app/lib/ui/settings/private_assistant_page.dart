// Which conversation the drawer's 「私人助理」 entry opens: the default fixed
// one, any session on this host, or none at all.

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../state/private_assistant_state.dart';
import '../../state/sessions_state.dart';
import 'settings_widgets.dart';

class PrivateAssistantPage extends ConsumerWidget {
  const PrivateAssistantPage({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final configured = ref.watch(privateAssistantProvider).value;
    final effective = configured == null
        ? privateAssistantSessionId
        : (configured.isEmpty ? null : configured);
    final sessions = ref.watch(sessionsProvider).value ?? const [];
    final controller = ref.read(privateAssistantProvider.notifier);
    final check = Icon(Icons.check, color: Theme.of(context).colorScheme.primary);
    return Scaffold(
      appBar: AppBar(title: const Text('私人助理')),
      body: ListView(
        children: [
          SettingsSection(
            title: '入口',
            children: [
              SettingsTile(
                title: '恢复默认',
                subtitle: '使用内置的私人助理会话',
                value: configured == null ? check : null,
                onTap: () => controller.setSession(null),
              ),
              SettingsTile(
                title: '不显示入口',
                subtitle: '抽屉顶部不再出现私人助理',
                value: configured == '' ? check : null,
                onTap: () => controller.setSession(''),
              ),
            ],
          ),
          SettingsSection(
            title: '选择会话',
            footer: const Text('选中后，抽屉顶部显示这个会话的入口，并把它从会话列表里隐藏。'),
            children: [
              for (final session in sessions)
                SettingsTile(
                  title: session.title?.isNotEmpty == true ? session.title! : session.sessionId,
                  subtitle: session.sessionId,
                  value: effective == session.sessionId ? check : null,
                  onTap: () => controller.setSession(session.sessionId),
                ),
            ],
          ),
        ],
      ),
    );
  }
}
