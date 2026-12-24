<?php

namespace NativePHP\MediaPlayer\Testing;

use Native\Mobile\Testing\FakeBridge;
use PHPUnit\Framework\Assert;

/**
 * Media player test vocabulary for the NativePHP testing suite, registered
 * as FakeBridge macros so app tests read in playback terms instead of raw
 * bridge method strings:
 *
 *     Native::fakeBridge()->withPlaybackStatus('playing', position: 12.0, duration: 180.0);
 *
 *     Native::test(NowPlaying::class)
 *         ->tap('play')
 *         ->assertPlayed('https://example.com/stream.mp3');
 *
 * The shared player is otherwise fire-and-forget — pause/resume/stop/seek
 * return no value — so those flows get assert* vocabulary only. Playback
 * state is the one thing the app reads back (getStatus()), so it gets the
 * with* scripting helper.
 *
 * Registered by MediaPlayerServiceProvider when the app is running unit
 * tests on a core whose FakeBridge supports macros.
 */
class MediaPlayerMacros
{
    public static function register(): void
    {
        /**
         * Script the playback status that getStatus() reports. Defaults to a
         * playing player at the start of the timeline; pass position/duration/
         * source to describe where playback is. State is one of the values the
         * facade documents: idle, playing, paused.
         */
        FakeBridge::macro('withPlaybackStatus', function (
            string $state = 'playing',
            float $position = 0.0,
            float $duration = 0.0,
            ?string $source = null,
        ) {
            return $this->respondTo('MediaPlayer.GetStatus', [
                'state' => $state,
                'position' => $position,
                'duration' => $duration,
                'source' => $source,
            ]);
        });

        /**
         * Assert playback was started — any source, or exactly $source when
         * given (a file path or URL passed to MediaPlayer::play()), and
         * optionally matching sanitized $expectedHeaders.
         *
         * @param  array<string, string>|null  $expectedHeaders
         */
        FakeBridge::macro('assertPlayed', function (?string $source = null, ?array $expectedHeaders = null) {
            if ($source === null && $expectedHeaders === null) {
                return $this->assertCalled('MediaPlayer.Play');
            }

            $calls = $this->callsTo('MediaPlayer.Play');

            if ($source !== null) {
                $played = array_map(
                    fn (array $call) => $call['params']['source'] ?? '',
                    $calls
                );

                $calls = array_values(array_filter(
                    $calls,
                    fn (array $call) => ($call['params']['source'] ?? '') === $source
                ));

                Assert::assertNotEmpty(
                    $calls,
                    "Expected [{$source}] to be played. Played: "
                        .($played === [] ? '(nothing)' : '['.implode('], [', $played).']')
                );
            } else {
                Assert::assertNotEmpty($calls, 'Expected MediaPlayer.Play to be called.');
            }

            if ($expectedHeaders !== null) {
                $normalizedExpected = $expectedHeaders;
                ksort($normalizedExpected);

                $actualHeadersList = array_map(function (array $call) {
                    $headers = $call['params']['headers'] ?? [];

                    return is_array($headers) ? $headers : [];
                }, $calls);

                $matched = false;
                foreach ($actualHeadersList as $actualHeaders) {
                    $normalizedActual = $actualHeaders;
                    ksort($normalizedActual);
                    if ($normalizedActual === $normalizedExpected) {
                        $matched = true;
                        break;
                    }
                }

                Assert::assertTrue(
                    $matched,
                    'Expected headers '.json_encode($normalizedExpected, JSON_UNESCAPED_SLASHES)
                        .' to be sent. Sent: '.json_encode($actualHeadersList, JSON_UNESCAPED_SLASHES)
                );
            }

            return $this;
        });

        /** Assert playback was paused (MediaPlayer::pause()). */
        FakeBridge::macro('assertPaused', function () {
            return $this->assertCalled('MediaPlayer.Pause');
        });

        /** Assert playback was stopped and the player released (MediaPlayer::stop()). */
        FakeBridge::macro('assertStopped', function () {
            return $this->assertCalled('MediaPlayer.Stop');
        });

        /**
         * Assert a seek happened — anywhere, or to exactly $to seconds when
         * given (MediaPlayer::seek()).
         */
        FakeBridge::macro('assertSeeked', function (?float $to = null) {
            if ($to === null) {
                return $this->assertCalled('MediaPlayer.Seek');
            }

            $positions = array_map(
                fn (array $call) => (float) ($call['params']['seconds'] ?? 0.0),
                $this->callsTo('MediaPlayer.Seek')
            );

            Assert::assertContains(
                $to,
                $positions,
                "Expected a seek to [{$to}]s. Seeked to: "
                    .($positions === []
                        ? '(nothing)'
                        : implode('s, ', array_map(fn (float $p) => rtrim(rtrim(sprintf('%.4f', $p), '0'), '.'), $positions)).'s')
            );

            return $this;
        });

        /**
         * Assert the speed was set — to anything, or to exactly $rate when
         * given (MediaPlayer::setRate()).
         */
        FakeBridge::macro('assertRateSet', function (?float $rate = null) {
            if ($rate === null) {
                return $this->assertCalled('MediaPlayer.SetRate');
            }

            $rates = array_map(
                fn (array $call) => (float) ($call['params']['rate'] ?? 1.0),
                $this->callsTo('MediaPlayer.SetRate')
            );

            Assert::assertContains(
                $rate,
                $rates,
                "Expected the speed set to [{$rate}]. Set to: ".($rates === [] ? '(nothing)' : implode(', ', $rates))
            );

            return $this;
        });

        /**
         * Assert a full-screen player was presented — any source, or exactly
         * $source when given (MediaPlayer::present()), and optionally
         * matching sanitized $expectedHeaders.
         *
         * @param  array<string, string>|null  $expectedHeaders
         */
        FakeBridge::macro('assertPresented', function (?string $source = null, ?array $expectedHeaders = null) {
            if ($source === null && $expectedHeaders === null) {
                return $this->assertCalled('MediaPlayer.Present');
            }

            $calls = $this->callsTo('MediaPlayer.Present');

            if ($source !== null) {
                $presented = array_map(
                    fn (array $call) => $call['params']['source'] ?? '',
                    $calls
                );

                $calls = array_values(array_filter(
                    $calls,
                    fn (array $call) => ($call['params']['source'] ?? '') === $source
                ));

                Assert::assertNotEmpty(
                    $calls,
                    "Expected [{$source}] to be presented. Presented: "
                        .($presented === [] ? '(nothing)' : '['.implode('], [', $presented).']')
                );
            } else {
                Assert::assertNotEmpty($calls, 'Expected MediaPlayer.Present to be called.');
            }

            if ($expectedHeaders !== null) {
                $normalizedExpected = $expectedHeaders;
                ksort($normalizedExpected);

                $actualHeadersList = array_map(function (array $call) {
                    $headers = $call['params']['headers'] ?? [];

                    return is_array($headers) ? $headers : [];
                }, $calls);

                $matched = false;
                foreach ($actualHeadersList as $actualHeaders) {
                    $normalizedActual = $actualHeaders;
                    ksort($normalizedActual);
                    if ($normalizedActual === $normalizedExpected) {
                        $matched = true;
                        break;
                    }
                }

                Assert::assertTrue(
                    $matched,
                    'Expected headers '.json_encode($normalizedExpected, JSON_UNESCAPED_SLASHES)
                        .' to be sent. Sent: '.json_encode($actualHeadersList, JSON_UNESCAPED_SLASHES)
                );
            }

            return $this;
        });

        /** Assert Picture-in-Picture was started (MediaPlayer::startPip()). */
        FakeBridge::macro('assertPipStarted', function () {
            return $this->assertCalled('MediaPlayer.StartPip');
        });

        /** Assert Picture-in-Picture was stopped (MediaPlayer::stopPip()). */
        FakeBridge::macro('assertPipStopped', function () {
            return $this->assertCalled('MediaPlayer.StopPip');
        });

        /** Assert nothing was played (no MediaPlayer::play() call). */
        FakeBridge::macro('assertNothingPlayed', function () {
            return $this->assertNotCalled('MediaPlayer.Play');
        });
    }
}
