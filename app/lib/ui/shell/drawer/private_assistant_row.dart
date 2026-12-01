// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../state/sessions_state.dart' show currentSessionProvider, privateAssistantSessionId;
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
