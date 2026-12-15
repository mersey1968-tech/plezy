import 'dart:math' as math;
import 'dart:ui' show FontFeature;

import 'package:flutter/material.dart';
import 'package:material_symbols_icons/symbols.dart';

import '../../../../i18n/strings.g.dart';
import '../../../../mpv/mpv.dart';
import 'performance_stats.dart';
import 'performance_stats_service.dart';

/// A toggleable overlay displaying real-time video player performance statistics.
///
/// Shows a single card with two columns of metrics organized by section.
/// Positioned in the top-left corner of the video player.
class PlayerPerformanceOverlay extends StatefulWidget {
  final Player player;

  /// Whether the card is actually visible. Auto-hide fades the overlay out
  /// without unmounting it, so the State survives; without this gate the
  /// 500 ms stats poll kept issuing ~37 blocking native property reads per
  /// tick behind a fully transparent widget.
  final bool active;
  final bool snapshotOnly;

  /// Whether the server is transcoding this stream, or null when the stream
  /// has no server play method (live TV, offline playback).
  final bool? isTranscoding;

  const PlayerPerformanceOverlay({super.key, required this.player, required this.active, this.isTranscoding, this.snapshotOnly = false});

  @override
  State<PlayerPerformanceOverlay> createState() => _PlayerPerformanceOverlayState();
}

class _PlayerPerformanceOverlayState extends State<PlayerPerformanceOverlay> {
  late final PerformanceStatsService _statsService;
  PerformanceStats _stats = const PerformanceStats.empty();

  @override
  void initState() {
    super.initState();
    _statsService = PerformanceStatsService(widget.player);
    _statsService.statsStream.listen((stats) {
      if (mounted) {
        setState(() {
          _stats = stats;
        });
      }
    });
    if (widget.active) _startStats();
  }

  void _startStats() {
    if (widget.snapshotOnly) {
      _statsService.refreshOnce();
    } else {
      _statsService.startPolling();
    }
  }

  @override
  void didUpdateWidget(PlayerPerformanceOverlay oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.active == oldWidget.active && widget.snapshotOnly == oldWidget.snapshotOnly) return;
    _statsService.stopPolling();
    // The last values stay on the card while it fades out; only the polling
    // stops.
    if (widget.active) {
      _startStats();
    } else {
      _statsService.stopPolling();
    }
  }

  @override
  void dispose() {
    _statsService.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final isMpv = _stats.playerType == 'mpv';

    final outputEncoding = switch (_stats.audioOutputEncoding) {
      2 || 3 || 4 || 21 || 22 => 'PCM',
      5 => 'AC-3 · Bitstream',
      6 => 'E-AC-3 · Bitstream',
      7 => 'DTS · Bitstream',
      8 => 'DTS-HD · Bitstream',
      13 => 'IEC 61937 · Bitstream',
      14 => 'TrueHD · Bitstream',
      18 => 'E-AC-3 JOC · Bitstream',
      _ => null,
    };
    final sourceTransfer = switch (_stats.sourceColorTransfer) {
      3 => 'SDR',
      6 => 'PQ (ST 2084)',
      7 => 'HLG',
      _ => null,
    };
    final sections = <Widget>[
      if (!isMpv && _stats.displayModeWidth != null && _stats.displayModeHeight != null)
        _buildSection(Symbols.monitor_rounded, 'DISPLAY MODE', [
          _metric(t.fileInfo.resolution, '${_stats.displayModeWidth} × ${_stats.displayModeHeight}'),
          if (_stats.displayFps != null) _metric('Refresh', '${_stats.displayFps!.toStringAsFixed(3)} Hz'),
          if (_stats.shiningStatus != null) _metric('Shining', _stats.shiningStatus!),
        ]),
      _buildSection(Symbols.videocam_rounded, t.fileInfo.video, [
        _metric(t.fileInfo.codec, _stats.videoCodec ?? t.common.notAvailable),
        _metric(t.fileInfo.resolution, _stats.resolution),
        if (sourceTransfer != null) _metric('Source transfer', sourceTransfer),
        if (_stats.hasValidVideoFps) _metric(t.performanceOverlay.fps, _stats.videoFpsFormatted),
        if (_stats.hasValidVideoBitrate) _metric(t.fileInfo.bitrate, _stats.videoBitrateFormatted),
        _metric(t.performanceOverlay.decoder, _stats.hwdecFormatted),
        if (!isMpv && _stats.videoDecoderName != null) _metric(t.performanceOverlay.rawDecoder, _stats.videoDecoderRaw),
        if (!isMpv) _metric(t.performanceOverlay.tunneling, _stats.tunneledPlaybackFormatted),
        if (_stats.aspectName != null && _stats.aspectName!.isNotEmpty)
          _metric(t.performanceOverlay.aspect, _stats.aspectName!),
        if (_stats.rotate != null && _stats.rotate != 0) _metric(t.performanceOverlay.rotation, _stats.rotateFormatted),
        if (_stats.dvSourceProfile != null) _metric(t.performanceOverlay.dvSource, _stats.dvSourceProfileFormatted),
        if (_stats.hasDvPlaybackPath) _metric(t.performanceOverlay.dvPath, _stats.dvPlaybackPathFormatted),
        if (_stats.dvConversionActive) _metric(t.performanceOverlay.p7Conversion, _stats.dvConversionFormatted),
      ]),
      _buildSection(Symbols.volume_up_rounded, t.fileInfo.audio, [
        if (_stats.audioCodec != null) _metric(t.fileInfo.codec, _stats.audioCodec!),
        if (outputEncoding != null) _metric('Output', outputEncoding),
        if (_stats.audioPassthrough) _metric(t.performanceOverlay.passthrough, _stats.audioPassthroughFormatted),
        _metric(t.performanceOverlay.sampleRate, _stats.sampleRateFormatted),
        _metric(t.fileInfo.channels, _stats.audioChannels ?? t.common.notAvailable),
        if (_stats.hasValidAudioBitrate) _metric(t.fileInfo.bitrate, _stats.audioBitrateFormatted),
        if (!isMpv && _stats.audioDecoderName != null)
          _metric(t.performanceOverlay.decoder, _stats.audioDecoderFormatted),
      ]),
      if (isMpv)
        _buildSection(Symbols.palette_rounded, t.performanceOverlay.color, [
          _metric(t.performanceOverlay.pixelFormat, _stats.pixelformat ?? t.common.notAvailable),
          if (_stats.hwPixelformat != null && _stats.hwPixelformat != _stats.pixelformat)
            _metric(t.performanceOverlay.hwFormat, _stats.hwPixelformat!),
          _metric(t.performanceOverlay.matrix, _stats.colormatrix ?? t.common.notAvailable),
          _metric(t.performanceOverlay.primaries, _stats.primaries ?? t.common.notAvailable),
          _metric(t.performanceOverlay.transfer, _stats.gamma ?? t.common.notAvailable),
        ]),
      _buildSection(Symbols.speed_rounded, t.performanceOverlay.performance, [
        if (isMpv) _metric(t.performanceOverlay.renderFps, _stats.actualFpsFormatted),
        if (isMpv) _metric(t.performanceOverlay.displayFps, _stats.displayFpsFormatted),
        if (isMpv) _metric(t.performanceOverlay.avSync, _stats.avsyncFormatted),
        _metric(t.performanceOverlay.dropped, _stats.droppedFramesFormatted),
        if (_stats.dvConversionActive) _metric(t.performanceOverlay.dvRpus, _stats.dvRpuCountFormatted),
        if (_stats.dvConversionActive) _metric(t.performanceOverlay.dvRpuAverage, _stats.dvAvgRpuConversionFormatted),
        if (_stats.dvConversionActive)
          _metric(t.performanceOverlay.dvSampleAverage, _stats.dvAvgSampleProcessingFormatted),
      ]),
      if (_stats.hasHdrMetadata)
        _buildSection(Symbols.hdr_on_rounded, t.videoSettings.hdr, [
          if (_stats.maxLuma != null) _metric(t.performanceOverlay.maxLuma, _stats.maxLumaFormatted),
          if (_stats.minLuma != null) _metric(t.performanceOverlay.minLuma, _stats.minLumaFormatted),
          if (_stats.maxCll != null) _metric(t.performanceOverlay.maxCll, _stats.maxCllFormatted),
          if (_stats.maxFall != null) _metric(t.performanceOverlay.maxFall, _stats.maxFallFormatted),
        ]),
      _buildSection(Symbols.memory_rounded, t.performanceOverlay.buffer, [
        _metric(t.fileInfo.duration, _stats.cacheDurationFormatted),
        if (isMpv) _metric(t.performanceOverlay.cacheUsed, _stats.cacheUsedFormatted),
        if (isMpv) _metric(t.performanceOverlay.cacheLimit, _stats.cacheLimitFormatted),
        if (!isMpv && _stats.hasValidBufferLimits)
          _metric(t.performanceOverlay.cacheLimit, _stats.bufferLimitsFormatted),
        if (isMpv) _metric(t.performanceOverlay.speed, _stats.cacheSpeedFormatted),
      ]),
      _buildSection(Symbols.apps_rounded, t.performanceOverlay.app, [
        _metric(t.performanceOverlay.player, _stats.playerTypeFormatted),
        if (widget.isTranscoding case final transcoding?)
          _metric(t.performanceOverlay.playMethod, transcoding ? t.fileInfo.transcoding : t.fileInfo.directPlay),
        _metric(t.performanceOverlay.memory, _stats.appMemoryFormatted),
        _metric(t.performanceOverlay.uiFps, _stats.uiFpsFormatted),
      ]),
    ];

    return LayoutBuilder(
      builder: (context, constraints) {
        // On height-limited screens (landscape phones) widen the card so the Wrap
        // packs sections side by side instead of stacking into an off-screen column.
        final compactHeight = constraints.hasBoundedHeight && constraints.maxHeight < 500;
        final cardMaxWidth = compactHeight && constraints.hasBoundedWidth
            ? math.min(constraints.maxWidth, 560.0)
            : 400.0;

        // Text scaling only inflates the intrinsic size that FittedBox scales right
        // back down, trading layout sharpness for nothing on this diagnostics card.
        return MediaQuery.withNoTextScaling(
          // scaleDown is a no-op when the content fits; it only shrinks the card when
          // it would otherwise be clipped by the bounds set at the embed site.
          child: FittedBox(
            fit: BoxFit.scaleDown,
            alignment: Alignment.topLeft,
            child: Container(
              constraints: BoxConstraints(maxWidth: cardMaxWidth),
              padding: const EdgeInsets.all(16),
              decoration: BoxDecoration(
                color: const Color(0xE6262626),
                borderRadius: const BorderRadius.all(Radius.circular(6)),
              ),
              child: Wrap(spacing: 24, runSpacing: 12, children: sections),
            ),
          ),
        );
      },
    );
  }

  Widget _buildSection(IconData icon, String title, List<_Metric> metrics) {
    return Column(
      crossAxisAlignment: .start,
      mainAxisSize: .min,
      children: [
        Row(
          mainAxisSize: .min,
          children: [
            Text(
              title.toUpperCase(),
              style: const TextStyle(color: Colors.white, fontSize: 12, fontWeight: .w600),
            ),
          ],
        ),
        const SizedBox(height: 4),
        ...metrics.map(_buildMetricRow),
      ],
    );
  }

  Widget _buildMetricRow(_Metric metric) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 2),
      child: Row(
        mainAxisSize: .min,
        children: [
          Text('${metric.label}: ', style: const TextStyle(color: Colors.white60, fontSize: 11)),
          Flexible(
            child: Text(
              metric.value,
              style: const TextStyle(color: Colors.white, fontSize: 10, fontWeight: .w500, fontFeatures: [FontFeature.tabularFigures()]),
              overflow: .ellipsis,
            ),
          ),
        ],
      ),
    );
  }

  _Metric _metric(String label, String value) => _Metric(label, value);
}

class _Metric {
  final String label;
  final String value;
  const _Metric(this.label, this.value);
}
