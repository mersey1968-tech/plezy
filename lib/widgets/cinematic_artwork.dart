import 'package:flutter/material.dart';

import '../utils/media_image_helper.dart';

/// Load the focused preview immediately, without a disk-backed cache.
/// Flutter's existing device-specific ImageCache budget bounds decoded RAM.
/// Do not evict previews when focus changes: revisiting an item should reuse
/// the decoded image whenever it remains within that budget.
class CinematicArtwork extends StatelessWidget {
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
  Widget build(BuildContext context) {
    if (!active || url.isEmpty) return const SizedBox.expand();
    return Image(
      image: MediaImageHelper.boundedDecode(
        NetworkImage(url, headers: const {'User-Agent': 'Plezy'}),
        memWidth: 1920,
        memHeight: 1080,
      ),
      fit: fit,
      alignment: Alignment.centerLeft,
      gaplessPlayback: false,
      errorBuilder: (_, __, ___) => const SizedBox.shrink(),
    );
  }
}
