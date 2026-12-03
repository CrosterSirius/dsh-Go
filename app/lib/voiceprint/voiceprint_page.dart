// 设置 › 语音 › 声纹: the switch, sensitivity, the enrolled clips, and the
// on-demand speaker model. Recording itself is on the enrolment page.

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../l10n/l10n.dart';
import '../ui/common/app_dialog.dart';
import '../ui/settings/settings_widgets.dart';
import '../ui/shell/page_frame.dart';
import '../ui/theme/app_icons.dart';
import 'voiceprint.dart';
import 'voiceprint_controller.dart';
import 'voiceprint_enroll_page.dart';

class VoiceprintPage extends ConsumerStatefulWidget {
  const VoiceprintPage({super.key});

  @override
  ConsumerState<VoiceprintPage> createState() => _VoiceprintPageState();
}

class _VoiceprintPageState extends ConsumerState<VoiceprintPage> {
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(ref.read(voiceprintProvider.notifier).refresh());
    });
  }

  Future<void> _record(BuildContext context, String kind) async {
    await Navigator.of(context).push(
      MaterialPageRoute<void>(builder: (_) => VoiceprintEnrollPage(onlyKind: kind)),
    );
    if (mounted) unawaited(ref.read(voiceprintProvider.notifier).refresh());
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final state = ref.watch(voiceprintProvider);
    final controller = ref.read(voiceprintProvider.notifier);
    final profile = state.profile;
    final saved = {for (final sample in profile.samples) sample.kind};
    return AppPage.list(
      title: l10n.voiceprintTitle,
      children: [
        SettingsSection(
          footer: Text(l10n.voiceprintFooter),
          children: [
            SettingsSwitchTile(
              key: const ValueKey('voiceprint-enabled'),
              icon: AppIcons.voice,
              title: l10n.voiceprintEnabled,
              subtitle: l10n.voiceprintEnabledHint,
              value: profile.enabled,
              onChanged: (on) => unawaited(controller.setEnabled(on)),
            ),
            SettingsTile(
              key: const ValueKey('voiceprint-no-headphones'),
              onTap: state.loading ? null : () => _record(context, 'speaker'),
              title: l10n.voiceprintStepNoHeadphones,
              value: Text(saved.contains('speaker') ? l10n.voiceprintEnrolled : l10n.voiceprintSampleMissing),
            ),
            SettingsTile(
              key: const ValueKey('voiceprint-headphones'),
              onTap: state.loading ? null : () => _record(context, 'headset'),
              title: l10n.voiceprintStepHeadphones,
              value: Text(saved.contains('headset') ? l10n.voiceprintEnrolled : l10n.voiceprintSampleMissing),
            ),
            SettingsTile(
              key: const ValueKey('voiceprint-distance'),
              onTap: state.loading ? null : () => _record(context, 'distance'),
              title: l10n.voiceprintStepDistance,
              value: Text(saved.contains('distance') ? l10n.voiceprintEnrolled : l10n.voiceprintOptionalMissing),
            ),
            SettingsTile(
              key: const ValueKey('voiceprint-mask'),
              onTap: state.loading ? null : () => _record(context, 'mask'),
              title: l10n.voiceprintStepMask,
              value: Text(saved.contains('mask') ? l10n.voiceprintEnrolled : l10n.voiceprintOptionalMissing),
            ),
            SettingsTile(
              key: const ValueKey('voiceprint-enroll'),
              title: profile.enrolled ? l10n.voiceprintReenroll : l10n.voiceprintEnroll,
              onTap: state.loading ? null : () => _enroll(context),
            ),
          ],
        ),
        SettingsSection(
          title: l10n.voiceprintSensitivity,
          footer: Text(l10n.voiceprintSensitivityHint),
          children: [
            SettingsSegmentTile<VoiceprintSensitivity>(
              key: const ValueKey('voiceprint-sensitivity'),
              title: l10n.voiceprintSensitivity,
              segments: [
                PillSegment(VoiceprintSensitivity.loose, l10n.voiceprintLoose),
                PillSegment(VoiceprintSensitivity.normal, l10n.voiceprintNormal),
                PillSegment(VoiceprintSensitivity.strict, l10n.voiceprintStrict),
              ],
              selected: profile.sensitivity,
              onChanged: (s) => unawaited(controller.setSensitivity(s)),
            ),
          ],
        ),
        SettingsSection(
          title: l10n.voiceprintModel,
          children: [
            SettingsTile(
              key: const ValueKey('voiceprint-model'),
              title: l10n.voiceprintModel,
              subtitle: state.model == VoiceprintModelStatus.downloading
                  ? l10n.voiceprintModelDownloading((state.fraction * 100).round())
                  : l10n.voiceprintModelHint,
              value: Text(switch (state.model) {
                VoiceprintModelStatus.ready => l10n.voiceprintModelReady,
                VoiceprintModelStatus.downloading => '${(state.fraction * 100).round()}%',
                VoiceprintModelStatus.failed => l10n.voiceprintModelFailed,
                VoiceprintModelStatus.absent => '',
              }),
              trailing: state.model == VoiceprintModelStatus.downloading
                  ? const SizedBox.square(dimension: 22, child: CircularProgressIndicator(strokeWidth: 2))
                  : state.model == VoiceprintModelStatus.ready
                  ? null
                  : TextButton(
                      onPressed: () => unawaited(controller.ensureModel()),
                      child: Text(l10n.voiceprintModelDownload),
                    ),
            ),
            if (state.error != null)
              SettingsTile(title: l10n.voiceprintModelFailed, subtitle: state.error.toString(), tint: 1),
          ],
        ),
        if (profile.enrolled)
          SettingsSection(
            children: [
              SettingsTile(
                key: const ValueKey('voiceprint-delete'),
                icon: AppIcons.delete,
                title: l10n.voiceprintDelete,
                danger: true,
                onTap: () => _delete(context),
              ),
            ],
          ),
        if (state.loading)
          const Padding(
            padding: EdgeInsets.all(24),
            child: Center(child: CircularProgressIndicator()),
          ),
      ],
    );
  }

  Future<void> _enroll(BuildContext context) async {
    final saved = await Navigator.of(context)
        .push<bool>(MaterialPageRoute(builder: (_) => const VoiceprintEnrollPage()));
    if (saved == true && mounted) {
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(context.l10n.voiceprintSaved)));
    }
  }

  Future<void> _delete(BuildContext context) async {
    final l10n = context.l10n;
    final ok = await showAppDialog<bool>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: Text(l10n.voiceprintDeleteTitle),
        content: Text(l10n.voiceprintDeleteBody),
        actions: [
          TextButton(onPressed: () => Navigator.pop(dialog, false), child: Text(l10n.voiceprintEnrollCancel)),
          FilledButton(
            key: const ValueKey('voiceprint-delete-ok'),
            onPressed: () => Navigator.pop(dialog, true),
            child: Text(l10n.voiceprintDelete),
          ),
        ],
      ),
    );
    if (ok == true) await ref.read(voiceprintProvider.notifier).delete();
  }
}
