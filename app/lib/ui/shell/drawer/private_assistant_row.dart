// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../state/session_attention_state.dart'
    show unreadSessionIdsProvider, pendingInteractionsProvider, PendingKind;
import '../../../state/sessions_state.dart'
    show currentSessionProvider, privateAssistantSessionId, sessionsProvider;
import '../../common/status_dot.dart';
import '../../theme/theme.dart';

/// 「私人助理」: one fixed destination above the filters. On the server host it
/// opens the same conversation the desktop entry uses; anywhere else it falls
/// back to a plain new chat. It lights up like a selected conversation while
/// that fixed session is the one on screen, and the session itself stays out
/// of the list below.
class PrivateAssistantRow extends ConsumerWidget {
  const PrivateAssistantRow({super.key, required this.onTap});

  final VoidCallback onTap;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final selected = ref.watch(currentSessionProvider) == privateAssistantSessionId;
    // The drawer filters this fixed session out of the state list, so read the
    // controller's full snapshot (watch the state to rebuild on running changes).
    ref.watch(sessionsProvider);
    final summary = ref
        .read(sessionsProvider.notifier)
        .allSessions
        .where((s) => s.sessionId == privateAssistantSessionId)
        .firstOrNull;
    final running = summary?.running ?? false;
    final pending = ref.watch(pendingInteractionsProvider)[privateAssistantSessionId];
    final unread = ref.watch(unreadSessionIdsProvider).contains(privateAssistantSessionId);
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final shape = Squircle.border(AppShape.md);
    // The same soft fill the drawer puts behind the current conversation.
    final fill = scheme.primary.withValues(alpha: scheme.brightness == Brightness.dark ? 0.18 : 0.09);
    return Padding(
      padding: const EdgeInsets.fromLTRB(10, 0, 10, 4),
      child: Semantics(
        button: true,
        selected: selected,
        label: '私人助理',
        onTap: onTap,
        excludeSemantics: true,
        child: Material(
          type: MaterialType.transparency,
          child: InkWell(
            onTap: onTap,
            customBorder: shape,
            child: Ink(
              decoration: ShapeDecoration(
                color: selected ? fill : Colors.transparent,
                shape: shape,
              ),
              height: 44,
              padding: const EdgeInsets.symmetric(horizontal: 10),
              child: Row(
                children: [
                  Expanded(
                    child: Text(
                      '私人助理',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: theme.textTheme.bodyLarge?.copyWith(
                        fontSize: 15,
                        height: 1.4,
                        color: scheme.onSurface,
                        fontWeight: selected ? FontWeight.w600 : FontWeight.w500,
                      ),
                    ),
                  ),
                  // 与普通会话行一致：待确认 > 正在生成 > 未读，否则显示「固定会话」。
                  if (pending != null)
                    Text(
                      pending.label,
                      key: const ValueKey('private-assistant-pending'),
                      maxLines: 1,
                      style: theme.textTheme.labelMedium?.copyWith(
                        color: DshColors.of(context).warning,
                        fontWeight: FontWeight.w500,
                      ),
                    )
                  else if (running)
                    const StatusDot(
                      key: ValueKey('private-assistant-running'),
                      tone: StatusTone.busy,
                      size: 7,
                    )
                  else if (unread)
                    Container(
                      key: const ValueKey('private-assistant-unread'),
                      width: 7,
                      height: 7,
                      decoration: BoxDecoration(
                        color: scheme.onSurfaceVariant,
                        shape: BoxShape.circle,
                      ),
                    )
                  else
                    Text(
                      '固定会话',
                      maxLines: 1,
                      style: theme.textTheme.labelMedium?.copyWith(
                        color: DshColors.of(context).textTertiary,
                        fontWeight: FontWeight.w400,
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
