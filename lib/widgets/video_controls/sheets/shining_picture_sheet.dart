import 'package:flutter/material.dart';
import 'package:material_symbols_icons/symbols.dart';
import '../../../mpv/player/platform/player_android.dart';
import '../../../services/settings_service.dart';
import '../../../widgets/focusable_list_tile.dart';
import 'base_video_control_sheet.dart';

class ShiningPictureSheet extends StatefulWidget {
  const ShiningPictureSheet({super.key, required this.player});
  final PlayerAndroid player;

  @override
  State<ShiningPictureSheet> createState() => _ShiningPictureSheetState();
}

class _ShiningPictureSheetState extends State<ShiningPictureSheet> {
  static const profiles = ['Native / original', 'Faithful', 'Enhanced', 'BBC', 'Shining Precision', 'Remaestro (720p SDR)'];
  final settings = SettingsService.instance;
  late int profile = settings.read(SettingsService.shiningProfile);
  late bool hdr = settings.read(SettingsService.shiningHdrOutput);
  bool busy = false;
  String status = '';

  Future<void> select(int value) async {
    if (busy || value == profile) return;
    setState(() => busy = true);
    try {
      await settings.write(SettingsService.shiningProfile, value);
      final applied = value > 0 && await widget.player.setShiningProfileLive(value);
      if (!mounted) return;
      setState(() {
        profile = value;
        status = applied ? 'Profile sent to active renderer' : 'Saved — applies on next playback';
      });
    } catch (_) {
      if (mounted) setState(() => status = 'Unable to apply profile');
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> toggleHdr() async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await settings.write(SettingsService.shiningHdrOutput, !hdr);
      if (mounted) setState(() {
        hdr = !hdr;
        status = 'Saved — output changes on next playback';
      });
    } catch (_) {
      if (mounted) setState(() => status = 'Unable to save HDR setting');
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => BaseVideoControlSheet(
    title: 'Picture',
    icon: Symbols.hdr_strong_rounded,
    child: ListView(
      shrinkWrap: true,
      children: [
        FocusableListTile(
          title: Text('SDR → HDR: ${hdr ? 'On' : 'Off'}'),
          subtitle: const Text('Off retains SDR upscaling. Output changes on next playback.'),
          trailing: Icon(hdr ? Icons.check_circle_outline : Icons.circle_outlined),
          onTap: busy ? null : toggleHdr,
        ),
        const Divider(),
        for (int i = 0; i < profiles.length; i++)
          FocusableListTile(
            title: Text(profiles[i]),
            subtitle: i == 5 ? const Text('New 720p reconstruction; other SDR resolutions retain Shining Precision.') : null,
            selected: profile == i,
            trailing: profile == i ? const Icon(Icons.check) : null,
            onTap: busy ? null : () => select(i),
          ),
        const Padding(
          padding: EdgeInsets.all(12),
          child: Text('Native HDR10 and Dolby Vision bypass processing. Native mode disables upscaling.'),
        ),
        if (status.isNotEmpty) Padding(padding: const EdgeInsets.all(12), child: Text(status)),
      ],
    ),
  );
}
