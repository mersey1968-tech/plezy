import 'package:flutter/material.dart';
import 'package:flutter_svg/flutter_svg.dart';

import '../../focus/focusable_text_field.dart';
import '../../services/cinema_tmdb_artwork.dart';
import '../../widgets/settings_page.dart';

class CinematicArtworkSettingsScreen extends StatefulWidget {
  const CinematicArtworkSettingsScreen({super.key});

  @override
  State<CinematicArtworkSettingsScreen> createState() => _CinematicArtworkSettingsScreenState();
}

class _CinematicArtworkSettingsScreenState extends State<CinematicArtworkSettingsScreen> {
  final _key = TextEditingController();
  bool _busy = true;
  String _status = '';

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final value = await CinemaTmdbArtwork.credential();
      if (!mounted) return;
      _key.text = value;
      setState(() {
        _busy = false;
        _status = value.isEmpty ? 'Plex artwork active' : 'TMDB credential saved';
      });
    } catch (_) {
      if (mounted) setState(() { _busy = false; _status = 'Unable to read saved setting'; });
    }
  }

  Future<void> _save({bool disable = false}) async {
    final value = disable ? '' : _key.text.trim();
    setState(() { _busy = true; _status = ''; });
    try {
      if (value.isNotEmpty && !await CinemaTmdbArtwork.validate(value)) {
        if (mounted) setState(() => _status = 'TMDB could not validate the credential. Check it and your connection.');
        return;
      }
      await CinemaTmdbArtwork.saveCredential(value);
      if (!mounted) return;
      if (disable) _key.clear();
      setState(() => _status = value.isEmpty ? 'Plex artwork active' : 'TMDB verified and enabled');
    } catch (_) {
      if (mounted) setState(() => _status = 'Unable to save artwork setting');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  void dispose() {
    _key.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => SettingsPage(
    title: const Text('Cinema artwork'),
    children: [
      Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            SvgPicture.asset('assets/rating_icons/tmdb.svg', width: 88),
            const SizedBox(height: 12),
            const Text('This product uses the TMDB API but is not endorsed or certified by TMDB.'),
            const SizedBox(height: 12),
            const Text('Enter your free TMDB API key (v3) or API Read Access Token. Get one at themoviedb.org/settings/api. Only the selected film’s IMDb ID is sent to TMDB.'),
            const SizedBox(height: 16),
            FocusableTextField(
              controller: _key,
              obscureText: true,
              decoration: const InputDecoration(labelText: 'TMDB API credential'),
            ),
            const SizedBox(height: 16),
            Wrap(spacing: 12, runSpacing: 12, children: [
              FilledButton(onPressed: _busy ? null : () => _save(), child: const Text('Verify and enable')),
              OutlinedButton(onPressed: _busy ? null : () => _save(disable: true), child: const Text('Use Plex only')),
            ]),
            const SizedBox(height: 12),
            Text(_busy ? 'Checking…' : _status),
          ],
        ),
      ),
    ],
  );
}
