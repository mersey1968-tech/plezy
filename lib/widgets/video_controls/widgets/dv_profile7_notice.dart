import 'dart:async';

import 'package:flutter/material.dart';

import '../../../mpv/mpv.dart';

/// A bounded, read-only diagnostic of the selected P7 decoder path.
/// Neither a P7 MIME type nor a Dolby Vision decoder proves FEL reconstruction.
class DvProfile7Notice extends StatefulWidget {
  const DvProfile7Notice({super.key, required this.player});

  final Player player;

  @override
  State<DvProfile7Notice> createState() => _DvProfile7NoticeState();
}

class _DvProfile7NoticeState extends State<DvProfile7Notice> {
  Timer? _timer;
  Map<String, dynamic>? _report;
  int _attempts = 0;

  @override
  void initState() {
    super.initState();
    if (widget.player.providesNativeStats) {
      _timer = Timer(const Duration(milliseconds: 700), _read);
    }
  }

  Future<void> _read() async {
    if (!mounted) return;
    _attempts++;
    try {
      final stats = await widget.player.getStats();
      if (!mounted) return;
      if (stats['playerType'] != 'exoplayer') return;
      final profile = (stats['dvSourceProfile'] as num?)?.toInt();
      if (profile != 7) return;
      final active = stats['dvConversionActive'] == true;
      final mode = stats['dvConversionMode']?.toString();
      final stripped = (stats['dvStrippedElNals'] as num?)?.toInt() ?? 0;
      // Allow the existing extractor counters a short time to settle.
      if (_attempts < 3 && active && stripped == 0) {
        _timer = Timer(const Duration(seconds: 1), _read);
        return;
      }
      final probe = stats['felProbeStatus']?.toString();
      if (probe != null && _attempts < 13 && (probe.startsWith('Collecting') || probe == 'Decoding EL')) {
        _timer = Timer(const Duration(seconds: 1), _read);
        return;
      }
      setState(() {
        _report = {
          'probe': probe,
          'probeDecoder': stats['felProbeDecoder'],
          'probeFrames': '${stats['felProbeDecoded'] ?? 0}/${stats['felProbeCaptured'] ?? 0}',
          'probePts': stats['felProbeMatched'],
          'probeMs': stats['felProbeElapsedMs'],
          'decoder': stats['videoDecoderName'] ?? 'Unknown',
          'route': stats['dvPlaybackPath'] ?? 'Unknown',
          'el': stripped > 0
              ? '$stripped enhancement NALs stripped'
              : 'Separate EL decoding not verified',
          'fel': active && (mode == 'DV81' || mode == 'HEVC_STRIP')
              ? 'Not reconstructed (conversion active)'
              : stripped > 0
                  ? 'Enhancement data removed'
                  : 'Unverified — native P7 is not proof of FEL',
          'rpu': stats['dvConvertedRpus'] ?? 0,
          'dropped': stats['videoDroppedFrames'],
        };
      });
      _timer = Timer(const Duration(seconds: 10), () {
        if (mounted) setState(() => _report = null);
      });
    } catch (_) {
      // A stats failure must never interrupt playback.
    }
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final report = _report;
    if (report == null) return const SizedBox.shrink();
    return Container(
      constraints: const BoxConstraints(maxWidth: 340),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: const Color(0xEB202020),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          const Text('DOLBY VISION · PROFILE 7',
              style: TextStyle(color: Colors.white, fontSize: 13, fontWeight: FontWeight.w600)),
          const SizedBox(height: 8),
          _line('Decoder', report['decoder']),
          _line('Decoder route', report['route']),
          _line('Enhancement layer', report['el']),
          _line('FEL reconstruction', report['fel']),
          if (report['probe'] != null) ...[
            _line('EL probe', report['probe']),
            _line('EL decoder', report['probeDecoder']),
            _line('EL frames decoded/captured', report['probeFrames']),
            _line('EL timestamps matched', report['probePts']),
            _line('EL decode ms', report['probeMs']),
          ],
          _line('Converted RPUs', report['rpu']),
          if (report['dropped'] != null) _line('Dropped frames', report['dropped']),
        ],
      ),
    );
  }

  Widget _line(String label, Object? value) => Padding(
    padding: const EdgeInsets.only(bottom: 4),
    child: Text('$label: ${value ?? "Unknown"}',
        style: const TextStyle(color: Colors.white70, fontSize: 12)),
  );
}
