import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_svg/flutter_svg.dart';

import '../services/cinema_tmdb_artwork.dart';
import '../utils/media_image_helper.dart';

class CinematicArtwork extends StatefulWidget {
  final String url;
  final String itemKey;
  final Future<String?> Function()? imdbLookup;
  final bool active;
  final BoxFit fit;

  const CinematicArtwork({
    super.key,
    required this.url,
    required this.itemKey,
    this.imdbLookup,
    required this.active,
    required this.fit,
  });

  @override
  State<CinematicArtwork> createState() => _CinematicArtworkState();
}

class _CinematicArtworkState extends State<CinematicArtwork> {
  Timer? _timer;
  int _generation = 0;
  String? _external;

  @override
  void initState() {
    super.initState();
    _schedule();
  }

  @override
  void didUpdateWidget(covariant CinematicArtwork oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.itemKey != widget.itemKey || oldWidget.active != widget.active ||
        (oldWidget.imdbLookup == null) != (widget.imdbLookup == null)) {
      _external = null;
      _schedule();
    }
  }

  void _schedule() {
    _timer?.cancel();
    final generation = ++_generation;
    final lookup = widget.imdbLookup;
    if (!widget.active || lookup == null) return;
    _timer = Timer(const Duration(milliseconds: 700), () async {
      if (!mounted || generation != _generation) return;
      try {
        final key = await CinemaTmdbArtwork.credential();
        if (!mounted || generation != _generation || key.isEmpty) return;
        final imdb = await lookup().timeout(const Duration(seconds: 4));
        if (!mounted || generation != _generation || imdb == null) return;
        final result = await CinemaTmdbArtwork.find(imdb, key);
        if (!mounted || generation != _generation || result == null) return;
        setState(() => _external = result);
      } catch (_) {
        // Plex remains visible during any external provider failure.
      }
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    _generation++;
    super.dispose();
  }

  ImageProvider _provider(String url, String agent) => MediaImageHelper.boundedDecode(
    NetworkImage(url, headers: {'User-Agent': agent}), memWidth: 1920, memHeight: 1080,
  );

  @override
  Widget build(BuildContext context) {
    if (!widget.active || widget.url.isEmpty) return const SizedBox.expand();
    final plex = Image(
      key: ValueKey(widget.url),
      image: _provider(widget.url, 'Plezy'),
      fit: widget.fit, alignment: Alignment.centerLeft, gaplessPlayback: false,
      errorBuilder: (_, __, ___) => const SizedBox.shrink(),
    );
    final external = _external;
    if (external == null) return plex;
    return Image(
      key: ValueKey(external),
      image: _provider(external, 'RefliteCinema'),
      fit: BoxFit.cover, alignment: Alignment.centerLeft, gaplessPlayback: false,
      errorBuilder: (_, __, ___) => plex,
      frameBuilder: (context, child, frame, synchronous) {
        if (frame == null) return plex;
        return Stack(fit: StackFit.expand, children: [
          child,
          Positioned(right: 4, bottom: 4, child: DecoratedBox(
            decoration: const BoxDecoration(color: Colors.black54),
            child: Padding(padding: const EdgeInsets.all(4),
              child: SvgPicture.asset('assets/rating_icons/tmdb.svg', width: 36, height: 20)),
          )),
        ]);
      },
    );
  }
}
