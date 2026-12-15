import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:plezy/mpv/mpv.dart';
import 'package:plezy/screens/video_player/widgets/paused_picture_dimmer.dart';
import 'package:plezy/widgets/video_controls/widgets/performance_overlay/performance_overlay.dart';

class _CountingStatsPlayer implements Player {
  final playingEvents = StreamController<bool>.broadcast();
  final completedEvents = StreamController<bool>.broadcast();
  @override
  PlayerState state = const PlayerState(playing: true);
  void playing(bool value) {
    state = state.copyWith(playing: value);
    playingEvents.add(value);
  }
  void complete() {
    state = state.copyWith(completed: true, playing: false);
    completedEvents.add(true);
  }
  Future<void> close() async {
    await playingEvents.close();
    await completedEvents.close();
  }
  int statsCalls = 0;

  @override
  late final PlayerStreams streams = PlayerStreams(
    playing: playingEvents.stream,
    completed: completedEvents.stream,
    buffering: Stream.empty(),
    position: Stream.empty(),
    duration: Stream.empty(),
    seekable: Stream.empty(),
    buffer: Stream.empty(),
    volume: Stream.empty(),
    rate: Stream.empty(),
    tracks: Stream.empty(),
    track: Stream.empty(),
    log: Stream.empty(),
    error: Stream.empty(),
    audioDevice: Stream.empty(),
    audioDevices: Stream.empty(),
    bufferRanges: Stream.empty(),
    playbackRestart: Stream.empty(),
    fileStarted: Stream.empty(),
    fileLoaded: Stream.empty(),
    fileLoadFailed: Stream.empty(),
    primaryMediaReady: Stream.empty(),
    backendSwitched: Stream.empty(),
  );

  @override
  bool get providesNativeStats => true;

  @override
  Future<Map<String, dynamic>> getStats() async {
    statsCalls++;
    return {'playerType': 'mpv', 'demuxer-cache-state': '{"fw-bytes":12582912}'};
  }

  @override
  Future<String> runtimePlayerType() async => 'mpv';

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}


void main() {
  testWidgets('pause, idle dim, remote wake, resume and EOF release all diagnostics', (tester) async {
    final player = _CountingStatsPlayer();
    final first = ValueNotifier(true);
    final buffering = ValueNotifier(false);
    final exiting = ValueNotifier(false);
    addTearDown(() async {
      await player.close();
      first.dispose();
      buffering.dispose();
      exiting.dispose();
    });
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: Stack(children: [
      const SizedBox.expand(),
      PausedPictureDimmer(player: player, hasFirstFrame: first, buffering: buffering, exiting: exiting, enabled: true),
    ]))));
    final info = find.byType(PlayerPerformanceOverlay);
    final shade = find.byWidgetPredicate((w) => w is ColoredBox && w.color == const Color(0xCC000000));
    expect(info, findsNothing);
    // A running movie must never acquire a pause timer or query diagnostics.
    await tester.pump(const Duration(minutes: 6));
    expect(player.statsCalls, 0);
    expect(shade, findsNothing);
    player.playing(false);
    await tester.pump();
    await tester.pump();
    expect(info, findsOneWidget);
    expect(player.statsCalls, 1);
    await tester.pump(const Duration(minutes: 4, seconds: 59));
    expect(shade, findsNothing);
    await tester.pump(const Duration(seconds: 1));
    expect(shade, findsOneWidget);
    await tester.sendKeyEvent(LogicalKeyboardKey.arrowRight);
    await tester.pump();
    expect(shade, findsNothing);
    expect(player.statsCalls, 1);
    await tester.pump(const Duration(minutes: 5));
    expect(shade, findsOneWidget);
    player.playing(true);
    await tester.pump();
    await tester.pump();
    expect(shade, findsNothing);
    expect(info, findsNothing);
    await tester.pump(const Duration(minutes: 6));
    expect(player.statsCalls, 1);
    player.playing(false);
    await tester.pump();
    await tester.pump();
    expect(player.statsCalls, 2);
    buffering.value = true;
    await tester.pump();
    expect(info, findsNothing);
    buffering.value = false;
    await tester.pump();
    await tester.pump();
    expect(info, findsOneWidget);
    player.complete();
    await tester.pump();
    await tester.pump();
    expect(info, findsNothing);
    await tester.pump(const Duration(minutes: 6));
    expect(shade, findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
  });
}
