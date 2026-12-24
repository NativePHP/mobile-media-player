<?php

namespace NativePHP\MediaPlayer;

use Stringable;

class MediaPlayer
{
    private const FORBIDDEN_HEADERS = [
        'host',
        'connection',
        'content-length',
        'transfer-encoding',
        'range',
        'accept-encoding',
    ];

    /**
     * Start (or replace) playback of a file path or URL on the shared player,
     * from `position` seconds in, at `rate` (1.0 is normal speed, 2.0 twice as fast).
     *
     * @param  array{loop?: bool, volume?: float, rate?: float, position?: float, headers?: array<string, scalar|Stringable>}  $options
     */
    public function play(string $source, array $options = []): bool
    {
        if (function_exists('nativephp_call')) {
            $payload = [
                'source' => $source,
                'loop' => (bool) ($options['loop'] ?? false),
                'volume' => (float) ($options['volume'] ?? 1.0),
                'rate' => max(0.25, min(4.0, (float) ($options['rate'] ?? 1.0))),
                'position' => max(0.0, (float) ($options['position'] ?? 0.0)),
                'headers' => (object) self::sanitizeHeaders($options['headers'] ?? []),
            ];

            $result = nativephp_call('MediaPlayer.Play', json_encode($payload));

            if ($result) {
                $decoded = json_decode($result, true);

                return (bool) ($decoded['success'] ?? false);
            }
        }

        return false;
    }

    /**
     * Pause the current playback
     */
    public function pause(): void
    {
        if (function_exists('nativephp_call')) {
            nativephp_call('MediaPlayer.Pause', json_encode([]));
        }
    }

    /**
     * Resume paused playback
     */
    public function resume(): void
    {
        if (function_exists('nativephp_call')) {
            nativephp_call('MediaPlayer.Resume', json_encode([]));
        }
    }

    /**
     * Stop playback and release the shared player
     */
    public function stop(): void
    {
        if (function_exists('nativephp_call')) {
            nativephp_call('MediaPlayer.Stop', json_encode([]));
        }
    }

    /**
     * Seek to a position in seconds
     */
    public function seek(float $seconds): void
    {
        if (function_exists('nativephp_call')) {
            nativephp_call('MediaPlayer.Seek', json_encode([
                'seconds' => $seconds,
            ]));
        }
    }

    /**
     * Set playback volume (0.0 - 1.0)
     */
    public function setVolume(float $volume): void
    {
        if (function_exists('nativephp_call')) {
            nativephp_call('MediaPlayer.SetVolume', json_encode([
                'volume' => max(0.0, min(1.0, $volume)),
            ]));
        }
    }

    /**
     * Set how fast playback goes: 1.0 is normal speed, 2.0 twice as fast. A paused
     * player stays paused and picks it up when it resumes.
     */
    public function setRate(float $rate): void
    {
        if (function_exists('nativephp_call')) {
            nativephp_call('MediaPlayer.SetRate', json_encode([
                'rate' => max(0.25, min(4.0, $rate)),
            ]));
        }
    }

    /**
     * Get the current playback status
     *
     * @return array{state: string, position: float, duration: float, source: string|null}
     */
    public function getStatus(): array
    {
        $default = [
            'state' => 'idle',
            'position' => 0.0,
            'duration' => 0.0,
            'source' => null,
        ];

        if (function_exists('nativephp_call')) {
            $result = nativephp_call('MediaPlayer.GetStatus', json_encode([]));

            if ($result) {
                $decoded = json_decode($result, true);

                if (is_array($decoded)) {
                    return [
                        'state' => (string) ($decoded['state'] ?? 'idle'),
                        'position' => (float) ($decoded['position'] ?? 0.0),
                        'duration' => (float) ($decoded['duration'] ?? 0.0),
                        'source' => isset($decoded['source']) && $decoded['source'] !== ''
                            ? (string) $decoded['source']
                            : null,
                    ];
                }
            }
        }

        return $default;
    }

    /**
     * Present a full-screen system player (AVPlayerViewController on iOS,
     * a full-screen playback activity on Android). The user dismisses it natively.
     *
     * Pass `position` (seconds) to start part-way through, or `pip` to allow
     * Picture-in-Picture on iOS and Android 8.0+ (on iOS, the app must also
     * enable `UIBackgroundModes: ['audio']`). When the player closes,
     * PresentedPlayerClosed fires with where the viewer stopped.
     *
     * @param  array{position?: float|int, rate?: float, headers?: array<string, scalar|Stringable>, pip?: bool}  $options
     */
    public function present(string $source, array $options = []): bool
    {
        if (function_exists('nativephp_call')) {
            $payload = [
                'source' => $source,
                'position' => max(0.0, (float) ($options['position'] ?? 0.0)),
                'rate' => max(0.25, min(4.0, (float) ($options['rate'] ?? 1.0))),
                'headers' => (object) self::sanitizeHeaders($options['headers'] ?? []),
                'pip' => (bool) ($options['pip'] ?? false),
            ];

            $result = nativephp_call('MediaPlayer.Present', json_encode($payload));

            if ($result) {
                $decoded = json_decode($result, true);

                return (bool) ($decoded['success'] ?? false);
            }
        }

        return false;
    }

    /**
     * Enter Picture-in-Picture mode for the active player when supported.
     */
    public function startPip(): bool
    {
        if (function_exists('nativephp_call')) {
            $result = nativephp_call('MediaPlayer.StartPip', json_encode([]));

            if ($result) {
                $decoded = json_decode($result, true);

                return (bool) ($decoded['success'] ?? false);
            }
        }

        return false;
    }

    /**
     * Exit Picture-in-Picture mode back inline (iOS inline player), or close
     * an active presented full-screen player (iOS and Android).
     */
    public function stopPip(): bool
    {
        if (function_exists('nativephp_call')) {
            $result = nativephp_call('MediaPlayer.StopPip', json_encode([]));

            if ($result) {
                $decoded = json_decode($result, true);

                return (bool) ($decoded['success'] ?? false);
            }
        }

        return false;
    }

    /**
     * Normalize HTTP headers to RFC 9110 token names mapped to safe ASCII values.
     *
     * @return array<string, string>
     */
    public static function sanitizeHeaders(mixed $headers): array
    {
        if (! is_array($headers)) {
            return [];
        }

        $clean = [];
        $seenLower = [];
        foreach ($headers as $name => $value) {
            if (! is_string($name) || preg_match('/^[!#$%&\'*+\-.^_`|~0-9A-Za-z]+$/D', $name) !== 1) {
                continue;
            }

            $lower = strtolower($name);
            if (in_array($lower, self::FORBIDDEN_HEADERS, true)) {
                continue;
            }

            if (! is_scalar($value) && ! $value instanceof Stringable) {
                continue;
            }

            $value = (string) $value;

            if (! mb_check_encoding($value, 'UTF-8')
                || preg_match('/[\x00-\x08\x0A-\x1F\x7F-\xFF]/', $value) === 1) {
                continue;
            }

            if (isset($seenLower[$lower]) && $seenLower[$lower] !== $name) {
                unset($clean[$seenLower[$lower]]);
            }
            $seenLower[$lower] = $name;
            $clean[$name] = trim($value, " \t");
        }

        return $clean;
    }
}
