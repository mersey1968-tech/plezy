import 'dart:async';

import 'package:flutter/material.dart';

import '../services/cinema_fanart.dart';
import '../utils/media_image_helper.dart';

/// Plex is always shown immediately. The external source is optional and
/// never blocks D-pad focus or requires persistent artwork storage.
class CinematicArtwork extends StatefulWidget {
  final String url;
  final String itemKey;
  final Future<String?> Function()? externalIdLookup;
  final bool active;
  final BoxFit fit;

  const CinematicArtwork({
    super.key,
    required this.url,
    required this.itemKey,
    this.externalIdLookup,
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
  static final _ids = <String, String>{};

  @override
  void initState() {
    super.initState();
    _schedule();
  }

  @override
  void didUpdateWidget(covariant CinematicArtwork oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.itemKey != widget.itemKey || oldWidget.active != widget.active ||
        (oldWidget.externalIdLookup == null) != (widget.externalIdLookup == null)) {
      _external = null;
      _schedule();
    }
  }

  void _schedule() {
    _timer?.cancel();
    final generation = ++_generation;
    final lookup = widget.externalIdLookup;
    final itemKey = widget.itemKey;
    if (!widget.active || lookup == null) return;
    _timer = Timer(const Duration(milliseconds: 450), () async {
      try {
        if (!await CinemaFanart.enabled || !mounted || generation != _generation) return;
        final id = _ids[itemKey] ?? await lookup().timeout(const Duration(seconds: 5));
        if (!mounted || generation != _generation || id == null) return;
        if (!_ids.containsKey(itemKey) && _ids.length >= 128) _ids.remove(_ids.keys.first);
        _ids[itemKey] = id;
        final url = await CinemaFanart.backdrop(id);
        if (!mounted || generation != _generation || url == null) return;
        setState(() => _external = url);
      } catch (_) {
        // Plex remains visible if the provider is unavailable.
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
    NetworkImage(url, headers: {'User-Agent': agent}),
    memWidth: 1920, memHeight: 1080,
  );

  @override
  Widget build(BuildContext context) {
    if (!widget.active || widget.url.isEmpty) return const SizedBox.expand();
    final plex = Image(
      key: ValueKey(widget.url),
      image: _provider(widget.url, 'Plezy'),
      fit: widget.fit,
      alignment: Alignment.centerLeft,
      gaplessPlayback: false,
      errorBuilder: (_, __, ___) => const SizedBox.shrink(),
    );
    final external = _external;
    if (external == null) return plex;
    return Image(
      key: ValueKey(external),
      image: _provider(external, 'RefliteCinema'),
      fit: BoxFit.cover,
      alignment: Alignment.centerLeft,
      gaplessPlayback: false,
      errorBuilder: (_, __, ___) => plex,
      frameBuilder: (context, child, frame, synchronous) {
        if (frame == null) return plex;
        return Stack(fit: StackFit.expand, children: [
          child,
          const Positioned(right: 4, bottom: 4, child: DecoratedBox(
            decoration: BoxDecoration(color: Colors.black54),
            child: Padding(padding: EdgeInsets.all(3),
              child: Text('fanart.tv', style: TextStyle(color: Colors.white, fontSize: 11))),
          )),
        ]);
      },
    );
  }
}
