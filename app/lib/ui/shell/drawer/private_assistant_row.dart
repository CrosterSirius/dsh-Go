// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.

import 'package:flutter/material.dart';

import '../../theme/theme.dart';

/// 「私人助理」: one fixed destination above the filters. On the server host it
/// opens the same conversation the desktop entry uses; anywhere else it falls
/// back to a plain new chat.
class PrivateAssistantRow extends StatelessWidget {
  const PrivateAssistantRow({super.key, required this.onTap});

  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final shape = Squircle.border(AppShape.md);
    return Padding(
      padding: const EdgeInsets.fromLTRB(10, 0, 10, 4),
      child: Semantics(
        button: true,
        label: '私人助理',
        onTap: onTap,
        excludeSemantics: true,
        // A row on the list's own grid, matching the companion row above it.
        child: Material(
          type: MaterialType.transparency,
          child: InkWell(
            onTap: onTap,
            customBorder: shape,
            child: ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 44),
              child: Padding(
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
                          fontWeight: FontWeight.w500,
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
      ),
    );
  }
}
