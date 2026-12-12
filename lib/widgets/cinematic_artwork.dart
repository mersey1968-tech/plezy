import 'dart:async';

import 'package:flutter/material.dart';

import '../utils/media_image_helper.dart';

/// Temporary, scroll-aware artwork for the cinema preview only.
/// NetworkImage uses Flutter's decoded memory cache, not the disk-backed
/// PlexImageCacheManager. The library's normal poster cache is unchanged.
class CinematicArtwork extends StatefulWidget {
  final String url;
  final bool active;
  final BoxFit fit;

  const CinematicArtwork({
    super.key,
    required this.url,
    required this.active,
    required this.fit,
  });

  @override
  State<CinematicArtwork> createState() => _CinematicArtworkState();
}

class _CinematicArtworkState extends State<CinematicArtwork> {
  static const _maxImages = 5;
  static const _settleDelay = Duration(milliseconds: 160);
  final _recent = <String, ImageProvider>{};
  Timer? _timer;
  ImageProvider? _current;

  @override
  void initState() {
    super.initState();
    _select();
  }

  @override
  void didUpdateWidget(covariant CinematicArtwork oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.url != widget.url || oldWidget.active != widget.active) {
      _select();
    }
  }

  void _select() {
    _timer?.cancel();
    if (!widget.active || widget.url.isEmpty) {
      _clear();
      return;
    }

    final url = widget.url;
    final cached = _recent.remove(url);
    if (cached != null) {
      _recent[url] = cached;
      _current = cached;
      return;
    }

    // Do not show the preceding film's image next to a different title.
    // Only a settled selection starts a fresh network request.
    _current = null;
    _timer = Timer(_settleDelay, () {
      if (!mounted || !widget.active || widget.url != url) return;
      final provider = MediaImageHelper.boundedDecode(
        NetworkImage(url, headers: const {'User-Agent': 'Plezy'}),
        memWidth: 1920,
        memHeight: 1080,
      );
      if (_recent.length >= _maxImages) {
        final oldest = _recent.remove(_recent.keys.first);
        if (oldest != null) unawaited(oldest.evict());
      }
      setState(() {
        _recent[url] = provider;
        _current = provider;
      });
    });
  }

  void _clear() {
    _current = null;
    for (final provider in _recent.values) {
      unawaited(provider.evict());
    }
    _recent.clear();
  }

  @override
  void dispose() {
    _timer?.cancel();
    _clear();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final provider = _current;
    if (provider == null) return const SizedBox.expand();
    return Image(
      image: provider,
      fit: widget.fit,
      alignment: Alignment.centerLeft,
      gaplessPlayback: false,
      errorBuilder: (_, __, ___) => const SizedBox.shrink(),
    );
  }
}
