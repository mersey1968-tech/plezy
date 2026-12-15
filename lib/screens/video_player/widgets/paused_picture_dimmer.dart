import 'dart:async';

import 'package:flutter/foundation.dart' show ValueListenable;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../../mpv/mpv.dart';
import '../../../services/pip_service.dart';
import '../../../widgets/video_controls/widgets/performance_overlay/performance_overlay.dart';

/// Dim a stationary paused picture without changing display/HDR settings,
/// touching the decoder or waking the playback clock.
class PausedPictureDimmer extends StatefulWidget {
  const PausedPictureDimmer({
    super.key,
    required this.player,
    required this.hasFirstFrame,
    required this.buffering,
    required this.exiting,
    required this.enabled,
    this.isTranscoding,
  });

  final Player player;
  final ValueListenable<bool> hasFirstFrame;
  final ValueListenable<bool> buffering;
  final ValueListenable<bool> exiting;
  final bool enabled;
  final bool? isTranscoding;

  @override
  State<PausedPictureDimmer> createState() => _PausedPictureDimmerState();
}

class _PausedPictureDimmerState extends State<PausedPictureDimmer> with WidgetsBindingObserver {
  static const _delay = Duration(minutes: 5);
  Timer? _timer;
  StreamSubscription<bool>? _playingSubscription;
  StreamSubscription<bool>? _completedSubscription;
  bool _showInfo = false;
  bool _dimmed = false;
  bool _foreground = true;
  final _pip = PipService().isPipActive;

  bool get _eligible =>
      _foreground &&
      widget.enabled &&
      widget.hasFirstFrame.value &&
      !widget.buffering.value &&
      !widget.exiting.value &&
      !_pip.value &&
      !widget.player.state.playing && !widget.player.state.completed;

  @override
  void initState() {
    super.initState();
    final lifecycle = WidgetsBinding.instance.lifecycleState;
    _foreground = lifecycle == null || lifecycle == AppLifecycleState.resumed;
    WidgetsBinding.instance.addObserver(this);
    HardwareKeyboard.instance.addHandler(_onKey);
    _pip.addListener(_sync);
    _attach();
    _sync();
  }

  void _attach() {
    widget.hasFirstFrame.addListener(_sync);
    widget.buffering.addListener(_sync);
    widget.exiting.addListener(_sync);
    _playingSubscription = widget.player.streams.playing.listen((_) => _sync());
    _completedSubscription = widget.player.streams.completed.listen((_) => _sync());
  }

  void _detach(PausedPictureDimmer target) {
    target.hasFirstFrame.removeListener(_sync);
    target.buffering.removeListener(_sync);
    target.exiting.removeListener(_sync);
    unawaited(_playingSubscription?.cancel());
    _playingSubscription = null;
    unawaited(_completedSubscription?.cancel());
    _completedSubscription = null;
  }

  @override
  void didUpdateWidget(PausedPictureDimmer oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.player != widget.player ||
        oldWidget.hasFirstFrame != widget.hasFirstFrame ||
        oldWidget.buffering != widget.buffering ||
        oldWidget.exiting != widget.exiting) {
      _detach(oldWidget);
      _timer?.cancel();
      _timer = null;
      _dimmed = false;
      _attach();
    }
    _sync();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    _foreground = state == AppLifecycleState.resumed;
    _sync();
  }

  bool _onKey(KeyEvent event) {
    if (event is KeyDownEvent || event is KeyRepeatEvent) {
      _timer?.cancel();
      _timer = null;
      _setDimmed(false);
      _sync();
    }
    // The existing remote controls still receive the key.
    return false;
  }

  void _setDimmed(bool value) {
    if (mounted && value != _dimmed) setState(() => _dimmed = value);
  }

  void _sync() {
    if (!mounted) return;
    final eligible = _eligible;
    if (_showInfo != eligible) setState(() => _showInfo = eligible);
    if (!eligible) {
      _timer?.cancel();
      _timer = null;
      _setDimmed(false);
      return;
    }
    if (_dimmed || _timer != null) return;
    _timer = Timer(_delay, () {
      _timer = null;
      if (_eligible) _setDimmed(true);
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    _detach(widget);
    _pip.removeListener(_sync);
    HardwareKeyboard.instance.removeHandler(_onKey);
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    if (!_showInfo && !_dimmed) return const SizedBox.shrink();
    return Positioned.fill(
      child: IgnorePointer(
        child: Stack(
          children: [
            if (_showInfo)
              Positioned(
                top: 96, left: 24, right: 24, bottom: 130,
                child: Align(
                  alignment: Alignment.topLeft,
                  child: RepaintBoundary(
                    child: PlayerPerformanceOverlay(
                      player: widget.player,
                      active: true,
                      snapshotOnly: true,
                      isTranscoding: widget.isTranscoding,
                    ),
                  ),
                ),
              ),
            if (_dimmed)
              const Positioned.fill(child: ColoredBox(color: Color(0xCC000000))),
          ],
        ),
      ),
    );
  }
}
