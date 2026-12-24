<?php

namespace NativePHP\MediaPlayer\Facades;

use Illuminate\Support\Facades\Facade;

/**
 * @method static bool play(string $source, array $options = [])
 * @method static void pause()
 * @method static void resume()
 * @method static void stop()
 * @method static void seek(float $seconds)
 * @method static void setVolume(float $volume)
 * @method static void setRate(float $rate)
 * @method static array getStatus()
 * @method static bool present(string $source, array $options = [])
 * @method static bool startPip()
 * @method static bool stopPip()
 *
 * @see \NativePHP\MediaPlayer\MediaPlayer
 */
class MediaPlayer extends Facade
{
    protected static function getFacadeAccessor(): string
    {
        return \NativePHP\MediaPlayer\MediaPlayer::class;
    }
}
