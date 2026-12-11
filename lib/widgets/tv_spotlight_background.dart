import 'dart:io';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../i18n/strings.g.dart';
import '../media/media_item.dart';
import '../media/media_item_types.dart';
import '../media/media_stream.dart';
import '../media/media_file_info.dart' show MediaFileInfo;
import '../utils/codec_utils.dart';
import '../media/media_server_client.dart';
import '../services/device_performance.dart';
import '../utils/content_utils.dart';
import '../utils/formatters.dart';
import '../utils/layout_constants.dart';
import '../utils/media_image_helper.dart';
import '../services/settings_service.dart';
import '../utils/tone_mapped_logo_image.dart';
import 'cycling_media_backdrop.dart';
import 'fitting_title_text.dart';
import 'fitted_metadata_line.dart';
import 'settings_builder.dart';
import 'media_rating_badge.dart';
import 'optimized_media_image.dart' show ClearLogoImage, blurArtwork;
import 'rasterized_gradient.dart';

class TvSpotlightBackground extends StatelessWidget {
  final MediaItem? item;
  final MediaServerClient? client;
  final bool hideSpoilers;
  final double contentBottom;
  final double? contentTop;
  final double? contentLeft;
  final bool compact;
  final bool shallowHome;
  final MediaItem? homeMetadata;
  final MediaFileInfo? homeFileInfo;
  final bool showInfo;
  final String? Function(String? artworkPath)? localArtworkPathResolver;
  final bool allowNetwork;

  /// Optional caller-owned fact appended to the existing metadata line.
  final Widget? metadataTrailing;

  const TvSpotlightBackground({
    super.key,
    required this.item,
    required this.client,
    this.hideSpoilers = false,
    this.contentBottom = 360,
    this.contentTop,
    this.contentLeft,
    this.compact = false,
    this.shallowHome = false,
    this.homeMetadata,
    this.homeFileInfo,
    this.showInfo = true,
    this.localArtworkPathResolver,
    this.allowNetwork = true,
    this.metadataTrailing,
  });

  double _scale(BuildContext context) => TvLayoutConstants.scaleOf(context);

  @override
  Widget build(BuildContext context) {
    final media = item;
    final bgColor = Theme.of(context).scaffoldBackgroundColor;

    // The gradients never differ between spotlight items, so only the artwork
    // cross-fades by image paint alpha. Keeping the gradients outside the
    // rotating layer avoids full-screen saveLayers on low-end TVs.
    final size = MediaQuery.sizeOf(context);
    final containerAspect = size.width / size.height;
    final fallbackPaths = media == null
        ? const <String>[]
        : <String>[...media.heroArtCandidates(containerAspectRatio: containerAspect), ?media.thumbPath];
    return SettingValueBuilder<bool>(
      pref: SettingsService.tvCornerSpotlightBackdrop,
      builder: (context, cornerBackdrop, _) {
        final backdropSize = shallowHome
            ? Size(size.width * 0.64, size.height * 0.68)
            : cornerBackdrop ? Size(size.width * 0.68, size.height * 0.72) : size;
        final backdrop = CyclingMediaBackdrop(
          mediaKey: media?.globalKey,
          imagePaths: shallowHome
              ? fallbackPaths.take(1).toList(growable: false)
              : media?.heroRotationPaths(containerAspectRatio: containerAspect) ?? const [],
          fallbackImagePaths: fallbackPaths,
          client: client,
          localArtworkPathResolver: localArtworkPathResolver == null ? null : (path) => localArtworkPathResolver!(path),
          allowNetwork: allowNetwork,
          // Always request at full-screen size: the corner box only crops the
          // layout. A mode-dependent size would change the transcode URL and
          // cold-start every cached backdrop when the setting is toggled.
          width: size.width,
          height: size.height,
          fallbackColor: media == null ? bgColor : Theme.of(context).colorScheme.surfaceContainerHighest,
        );
        return Stack(
          fit: StackFit.expand,
          children: [
            RepaintBoundary(
              child: (shallowHome || cornerBackdrop) ? _buildCornerBackdrop(backdropSize, backdrop) : blurArtwork(backdrop),
            ),
            _buildHorizontalScrim(bgColor),
            RasterizedGradient(
              gradient: LinearGradient(
                begin: Alignment.topCenter,
                end: Alignment.bottomCenter,
                // Hard stop at the clear point so neither ramp blends toward
                // the other's color while fading out.
                colors: [
                  Colors.black.withValues(alpha: 0.45),
                  Colors.black.withValues(alpha: 0),
                  bgColor.withValues(alpha: 0),
                  bgColor.withValues(alpha: 0.96),
                ],
                stops: shallowHome ? const [0.0, 0.30, 0.30, 0.76] : const [0.0, 0.38, 0.38, 1.0],
              ),
            ),
            if (media != null && showInfo)
              Positioned(
                left: contentLeft ?? TvLayoutConstants.horizontalInset,
                right: MediaQuery.sizeOf(context).width * 0.43,
                top: contentTop,
                bottom: contentBottom,
                // The info block still cross-fades via AnimatedSwitcher, but its
                // saveLayers are bounded to the text region, not the screen.
                child: AnimatedSwitcher(
                  duration: DevicePerformance.reducedDuration(const Duration(milliseconds: 280)),
                  switchInCurve: Curves.easeOutCubic,
                  switchOutCurve: Curves.easeOutCubic,
                  // Expand instead of the default loose centered Stack so the
                  // info keeps filling the region and bottom-left aligning.
                  layoutBuilder: (currentChild, previousChildren) =>
                      Stack(fit: StackFit.expand, children: [...previousChildren, ?currentChild]),
                  child: KeyedSubtree(
                    key: ValueKey(media.globalKey),
                    child: LayoutBuilder(
                      builder: (context, constraints) {
                        if (!constraints.hasBoundedHeight || constraints.maxHeight <= 0 || constraints.maxWidth <= 0) {
                          return Align(alignment: .bottomLeft, child: _buildInfo(context, media, constraints.maxWidth));
                        }

                        return Align(
                          alignment: .bottomLeft,
                          child: FittedBox(
                            fit: BoxFit.scaleDown,
                            alignment: .bottomLeft,
                            child: SizedBox(
                              width: constraints.maxWidth,
                              child: _buildInfo(context, media, constraints.maxWidth),
                            ),
                          ),
                        );
                      },
                    ),
                  ),
                ),
              ),
          ],
        );
      },
    );
  }

  /// Corner spotlight: artwork pinned to the top-right corner, left and
  /// bottom edges feathered into the scaffold background so the info block
  /// sits on a calm surface instead of the image.
  Widget _buildCornerBackdrop(Size backdropSize, Widget backdrop) {
    return Align(
      alignment: Alignment.topRight,
      child: SizedBox(
        width: backdropSize.width,
        height: backdropSize.height,
        child: ShaderMask(
          shaderCallback: (rect) =>
              const LinearGradient(colors: [Colors.transparent, Colors.white], stops: [0.0, 0.35]).createShader(rect),
          blendMode: BlendMode.dstIn,
          child: ShaderMask(
            shaderCallback: (rect) => const LinearGradient(
              begin: Alignment.topCenter,
              end: Alignment.bottomCenter,
              colors: [Colors.white, Colors.white, Colors.transparent],
              stops: [0.0, 0.55, 1.0],
            ).createShader(rect),
            blendMode: BlendMode.dstIn,
            child: backdrop,
          ),
        ),
      ),
    );
  }

  Widget _buildHorizontalScrim(Color bgColor) {
    return RasterizedGradient(
      gradient: LinearGradient(
        begin: Alignment.centerLeft,
        end: Alignment.centerRight,
        colors: shallowHome
            ? [bgColor.withValues(alpha: 0.99), bgColor.withValues(alpha: 0.91), bgColor.withValues(alpha: 0)]
            : [bgColor.withValues(alpha: 0.86), bgColor.withValues(alpha: 0.32), bgColor.withValues(alpha: 0)],
        stops: shallowHome ? const [0.0, 0.38, 0.85] : const [0.0, 0.56, 1.0],
      ),
    );
  }

  Widget _buildInfo(BuildContext context, MediaItem media, double width) {
    final scale = _scale(context);
    final colorScheme = Theme.of(context).colorScheme;
    final shouldHideSpoiler = hideSpoilers && media.shouldHideSpoiler;
    final summary = shouldHideSpoiler ? null : (shallowHome ? homeMetadata?.summary ?? media.summary : media.summary);
    final title = media.grandparentTitle ?? media.displayTitle;

    return Column(
      crossAxisAlignment: .start,
      mainAxisSize: .min,
      children: [
        if (shallowHome) _buildTitle(context, title) else _buildLogoOrTitle(context, media, title, width),
        SizedBox(height: _sectionGap(scale)),
        _buildMetadataLine(context, media),
        if (shallowHome) ..._buildHomeDetails(context, media),
        if (summary != null && summary.isNotEmpty) ...[
          SizedBox(height: _sectionGap(scale)),
          Text(
            summary,
            maxLines: shallowHome ? 4 : compact ? 3 : 4,
            overflow: .ellipsis,
            style: Theme.of(context).textTheme.bodyLarge?.copyWith(
              color: colorScheme.onSurface.withValues(alpha: 0.78),
              fontSize: _summaryFontSize(scale),
              height: compact ? 1.34 : 1.45,
            ),
          ),
        ] else if (!shallowHome && shouldHideSpoiler && media.isEpisode) ...[
          SizedBox(height: _sectionGap(scale)),
          Text(
            media.title ?? '',
            maxLines: 2,
            overflow: .ellipsis,
            style: Theme.of(context).textTheme.bodyLarge?.copyWith(
              color: colorScheme.onSurface.withValues(alpha: 0.72),
              fontSize: _summaryFontSize(scale),
              height: compact ? 1.34 : 1.45,
            ),
          ),
        ],
      ],
    );
  }

  /// Use the metadata already carried by home hubs: no request on every
  /// remote keypress, and no assumption about a version that has not been picked.
  List<Widget> _buildHomeDetails(BuildContext context, MediaItem media) {
    final scale = _scale(context);
    final colors = Theme.of(context).colorScheme;
    final detailStyle = TextStyle(
      color: colors.onSurface.withValues(alpha: 0.90),
      fontSize: 17 * scale,
      fontWeight: FontWeight.w500,
    );
    final details = <Widget>[];
    void addLine(String text) {
      if (text.trim().isEmpty) return;
      details.add(SizedBox(height: 4 * scale));
      details.add(Text(text, maxLines: 1, overflow: TextOverflow.ellipsis, style: detailStyle));
    }

    if (media.isEpisode) addLine(media.title ?? '');
    final duration = media.durationMs ?? 0;
    final offset = media.viewOffsetMs ?? 0;
    if (duration > 0 && offset > 0 && offset < duration) {
      final progress = offset / duration;
      final remainingMinutes = ((duration - offset) / 60000).ceil();
      details.add(SizedBox(height: 5 * scale));
      details.add(Row(
        children: [
          SizedBox(
            width: 112 * scale,
            child: LinearProgressIndicator(
              value: progress,
              minHeight: 3 * scale,
              color: colors.primary,
              backgroundColor: colors.onSurface.withValues(alpha: 0.20),
            ),
          ),
          SizedBox(width: 9 * scale),
          Flexible(child: Text('${(progress * 100).round()}% watched  ·  $remainingMinutes min remaining',
            maxLines: 1, overflow: TextOverflow.ellipsis, style: detailStyle)),
        ],
      ));
    }
    final facts = <String>[];
    final versions = media.mediaVersions;
    final fileVersions = homeFileInfo?.versions;
    if (fileVersions != null && fileVersions.isNotEmpty) {
      for (final version in fileVersions.take(2)) {
        final streams = version.parts.expand((part) => part.streams);
        final ranges = streams.where((stream) => stream.kind == MediaStreamKind.video)
            .map((stream) => stream.videoRange.label).whereType<String>().toSet();
        final audio = version.audioCodec;
        final video = version.videoCodec;
        final resolution = version.resolutionFormatted;
        final fps = version.videoFrameRateLabel;
        final channels = CodecUtils.formatAudioChannels(version.audioChannels);
        final audioLabel = audio == null ? null :
            [CodecUtils.formatAudioCodec(audio, profile: version.audioProfile), if (channels != null) channels].join(' ');
        final format = <String>[
          if (fileVersions.length > 1) 'Version ${fileVersions.indexOf(version) + 1}',
          if (resolution != null) resolution,
          if (video != null) CodecUtils.formatVideoCodec(video),
          ...ranges,
          if (fps != null) fps,
          if (audioLabel != null) audioLabel,
          if (version.bitrateFormatted != null) version.bitrateFormatted!,
        ];
        addLine(format.join('  ·  '));
      }
      if (fileVersions.length > 2) facts.add('${fileVersions.length} versions available');
    } else if (versions != null && versions.length == 1) {
      final version = versions.single;
      final streams = version.parts.expand((part) => part.streams).toList();
      final video = streams.where((stream) => stream.kind == MediaStreamKind.video);
      final audio = streams.where((stream) => stream.kind == MediaStreamKind.audio).toList();
      facts.add(version.displayLabel);
      if (video.any((stream) => stream.dolbyVision)) {
        facts.add('Dolby Vision');
      } else if (video.any((stream) => stream.hdr)) {
        facts.add('HDR');
      }
      if (audio.isNotEmpty) {
        final track = audio.firstWhere((stream) => stream.selected,
          orElse: () => audio.firstWhere((stream) => stream.isDefault, orElse: () => audio.first));
        final codec = track.codec;
        if (codec != null && codec.isNotEmpty) facts.add(codec.toUpperCase());
      }
    } else if (versions != null && versions.length > 1) {
      facts.add('${versions.length} versions');
    }
    final genres = homeMetadata?.genres ?? media.genres;
    if (genres != null && genres.isNotEmpty) facts.addAll(genres.take(2));
    if (facts.isNotEmpty) addLine(facts.join('  ·  '));
    final directors = homeMetadata?.directors ?? media.directors;
    final cast = homeMetadata?.roles ?? media.roles;
    if (directors != null && directors.isNotEmpty) addLine('Director: ${directors.take(2).join(', ')}');
    if (cast != null && cast.isNotEmpty) addLine('Cast: ${cast.take(3).map((role) => role.tag).join(', ')}');
    return details;
  }

  /// The logo is contained within its slot; the title fallback gets
  /// [ClearLogoImage.fallbackWidthFor] of the info block's [availableWidth]
  /// at the slot's height (#1796).
  Widget _buildLogoOrTitle(BuildContext context, MediaItem media, String title, double availableWidth) {
    final theme = Theme.of(context);
    // The spotlight scrim washes artwork toward the scaffold background, so
    // light themes recolor light-toned logos to stay visible.
    final logoToneTarget = logoToneTargetFor(
      surface: theme.scaffoldBackgroundColor,
      foreground: theme.colorScheme.onSurface,
    );
    final scale = _scale(context);
    final logoPath = media.clearLogoPath;
    final logoWidth = math.min(_logoWidth(scale), availableWidth);
    final logoHeight = _logoHeight(scale);
    final width = ClearLogoImage.fallbackWidthFor(logoWidth: logoWidth, available: availableWidth);
    if (logoPath == null || logoPath.isEmpty) {
      return SizedBox(width: width, height: logoHeight, child: _buildTitle(context, title));
    }
    final pixelRatio = MediaImageHelper.artworkPixelRatio(context, imageType: ImageType.heroLogo);
    final (logoMemWidth, logoMemHeight) = MediaImageHelper.getMemCacheDimensions(
      displayWidth: (logoWidth * pixelRatio).round(),
      displayHeight: (logoHeight * pixelRatio).round(),
      imageType: ImageType.heroLogo,
    );

    final localLogoPath = localArtworkPathResolver?.call(logoPath);
    if (localLogoPath != null && File(localLogoPath).existsSync()) {
      final bounded = MediaImageHelper.boundedDecode(
        FileImage(File(localLogoPath)),
        memWidth: logoMemWidth,
        memHeight: logoMemHeight,
      );
      return SizedBox(
        width: width,
        height: logoHeight,
        child: Align(
          alignment: .centerLeft,
          child: blurArtwork(
            Image(
              image: logoToneTarget == null
                  ? bounded
                  : ToneMappedLogoImage(bounded, target: logoToneTarget, remapMixed: false),
              width: logoWidth,
              height: logoHeight,
              fit: BoxFit.contain,
              filterQuality: MediaImageHelper.artworkFilterQuality(context, ImageType.heroLogo),
              alignment: .centerLeft,
              // Replaces the image under Align's loose constraints, so it
              // takes the whole title slot rather than the logo's.
              errorBuilder: (context, error, stackTrace) => SizedBox.expand(child: _buildTitle(context, title)),
            ),
            sigma: 10,
            clip: false,
          ),
        ),
      );
    }

    return ClearLogoImage(
      client: client,
      logoPath: logoPath,
      width: logoWidth,
      height: logoHeight,
      fallbackWidth: width,
      fadeInDuration: DevicePerformance.reducedDuration(const Duration(milliseconds: 200)),
      logoToneTarget: logoToneTarget,
      fallbackBuilder: (context) => _buildTitle(context, title),
    );
  }

  Widget _buildTitle(BuildContext context, String title) {
    final scale = _scale(context);
    final colorScheme = Theme.of(context).colorScheme;
    return FittingTitleText(
      title,
      style: Theme.of(context).textTheme.displaySmall?.copyWith(
        color: colorScheme.onSurface,
        fontSize: _titleFontSize(scale),
        fontWeight: .w700,
        shadows: [Shadow(color: colorScheme.surface.withValues(alpha: 0.8), blurRadius: 12)],
      ),
    );
  }

  Widget _buildMetadataLine(BuildContext context, MediaItem media) {
    final scale = _scale(context);
    final colorScheme = Theme.of(context).colorScheme;
    final episodeLabel = formatSeasonEpisodeLabel(media.parentIndex, media.index);
    final textStyle = TextStyle(
      color: colorScheme.onSurface,
      fontSize: _metadataFontSize(scale),
      fontWeight: .w700,
      letterSpacing: 0.1,
    );

    final parts = <MetadataLinePart>[];
    if (media.isEpisode && episodeLabel != null) parts.add(MetadataLineText(episodeLabel, dropPriority: 0));
    if (media.isMovie) {
      parts.add(MetadataLineText(t.discover.movie, dropPriority: 3));
    } else if (media.isShow) {
      parts.add(MetadataLineText(t.discover.tvShow, dropPriority: 3));
    }
    // Hub listings carry the scalar rating pair, so the dashboard spotlight
    // shows every score the shelf request already returned — no per-item
    // hydration to lengthen it.
    final ratings = mediaRatingsFor(shallowHome ? homeMetadata ?? media : media);
    if (ratings.isNotEmpty) parts.add(MetadataLineRatings(ratings, dropPriority: 4));
    if (media.contentRating != null) {
      parts.add(MetadataLineText(formatContentRating(media.contentRating!), dropPriority: 2));
    }
    if (media.durationMs != null) {
      parts.add(MetadataLineText(formatDurationTextual(media.durationMs!), dropPriority: 1));
    }
    if (media.isEpisode && media.originallyAvailableAt != null) {
      parts.add(MetadataLineText(formatFullDate(media.originallyAvailableAt!), dropPriority: 0));
    } else if (media.year != null) {
      parts.add(MetadataLineText(media.year.toString(), dropPriority: 0));
    }

    final line = parts.isEmpty
        ? null
        : FittedMetadataLine(
            textStyle: textStyle,
            parts: parts,
            ratingIconSize: textStyle.fontSize,
            ratingSpacing: 4 * scale,
            ratingEntrySpacing: 12 * scale,
          );
    final trailing = metadataTrailing;
    if (trailing == null) return line ?? const SizedBox.shrink();
    if (line == null) return trailing;
    // The trailing fact is caller-owned and always shown; the line fits
    // itself into whatever width the trailing widget leaves over.
    return Row(
      mainAxisSize: .min,
      children: [
        Flexible(child: line),
        Text(FittedMetadataLine.separator, maxLines: 1, style: textStyle),
        trailing,
      ],
    );
  }

  double _sectionGap(double scale) => (shallowHome ? 5 : compact ? 10 : 16) * scale;

  double _logoWidth(double scale) =>
      (compact ? TvLayoutConstants.compactHeroLogoWidth : TvLayoutConstants.heroLogoWidth) * scale;

  double _logoHeight(double scale) =>
      (compact ? TvLayoutConstants.compactHeroLogoHeight : TvLayoutConstants.heroLogoHeight) * scale;

  double _titleFontSize(double scale) => (shallowHome ? 40 : compact ? 36 : 54) * scale;

  double _metadataFontSize(double scale) => (shallowHome ? 18 : compact ? 16 : 18) * scale;

  double _summaryFontSize(double scale) => (shallowHome ? 20 : compact ? 18 : 20) * scale;
}
