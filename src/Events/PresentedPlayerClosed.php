<?php

namespace NativePHP\MediaPlayer\Events;

use Illuminate\Foundation\Events\Dispatchable;
use Illuminate\Queue\SerializesModels;
use Native\Mobile\Events\Contracts\DispatchableFromNative;

/**
 * The full-screen player opened by MediaPlayer::present() was closed.
 * Position and duration are in seconds; duration is 0 when unknown.
 */
class PresentedPlayerClosed implements DispatchableFromNative
{
    use Dispatchable, SerializesModels;

    public function __construct(
        public string $source = '',
        public float $position = 0.0,
        public float $duration = 0.0,
        public bool $finished = false,
    ) {}
}
