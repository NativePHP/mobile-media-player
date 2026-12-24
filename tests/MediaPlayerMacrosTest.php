<?php

/**
 * The media player test vocabulary this plugin registers on the FakeBridge
 * (withPlaybackStatus / assertPlayed / assertPaused / assertStopped /
 * assertSeeked / assertNothingPlayed) — the sugar app developers use instead
 * of raw bridge method strings.
 *
 * Skipped on cores whose FakeBridge predates macro support.
 */

use Native\Mobile\Testing\FakeBridge;
use Native\Mobile\Testing\Native;
use NativePHP\MediaPlayer\MediaPlayer;
use PHPUnit\Framework\AssertionFailedError;
use Tests\TestCase;

uses(TestCase::class);

beforeEach(function () {
    if (! method_exists(FakeBridge::class, 'macro')) {
        $this->markTestSkipped('This core\'s FakeBridge does not support macros.');
    }

    $this->bridge = Native::fakeBridge();
});

describe('withPlaybackStatus()', function () {
    it('scripts the status getStatus() reports', function () {
        $this->bridge->withPlaybackStatus('playing', position: 12.0, duration: 180.0, source: 'song.mp3');

        expect((new MediaPlayer)->getStatus())->toBe([
            'state' => 'playing',
            'position' => 12.0,
            'duration' => 180.0,
            'source' => 'song.mp3',
        ]);
    });

    it('defaults to a playing player at the start of the timeline', function () {
        $this->bridge->withPlaybackStatus();

        expect((new MediaPlayer)->getStatus())->toBe([
            'state' => 'playing',
            'position' => 0.0,
            'duration' => 0.0,
            'source' => null,
        ]);
    });
});

describe('assertPlayed()', function () {
    it('passes when any source was played', function () {
        (new MediaPlayer)->play('anything.mp3');

        $this->bridge->assertPlayed();
    });

    it('matches the exact played source', function () {
        (new MediaPlayer)->play('first.mp3');
        (new MediaPlayer)->play('https://example.com/stream.mp3');

        $this->bridge->assertPlayed('https://example.com/stream.mp3');
    });

    it('fails when nothing was played', function () {
        expect(fn () => $this->bridge->assertPlayed())
            ->toThrow(AssertionFailedError::class);
    });

    it('fails when a different source was played, naming what was', function () {
        (new MediaPlayer)->play('actual.mp3');

        expect(fn () => $this->bridge->assertPlayed('expected.mp3'))
            ->toThrow(AssertionFailedError::class, 'actual.mp3');
    });
});

describe('assertPaused()', function () {
    it('passes after a pause', function () {
        (new MediaPlayer)->pause();

        $this->bridge->assertPaused();
    });

    it('fails when nothing was paused', function () {
        expect(fn () => $this->bridge->assertPaused())
            ->toThrow(AssertionFailedError::class);
    });
});

describe('assertStopped()', function () {
    it('passes after a stop', function () {
        (new MediaPlayer)->stop();

        $this->bridge->assertStopped();
    });

    it('fails when nothing was stopped', function () {
        expect(fn () => $this->bridge->assertStopped())
            ->toThrow(AssertionFailedError::class);
    });
});

describe('assertSeeked()', function () {
    it('passes when a seek happened anywhere', function () {
        (new MediaPlayer)->seek(30.0);

        $this->bridge->assertSeeked();
    });

    it('matches the exact seek position', function () {
        (new MediaPlayer)->seek(10.0);
        (new MediaPlayer)->seek(42.5);

        $this->bridge->assertSeeked(42.5);
    });

    it('fails when no seek happened', function () {
        expect(fn () => $this->bridge->assertSeeked())
            ->toThrow(AssertionFailedError::class);
    });

    it('fails when a different position was sought, naming what was', function () {
        (new MediaPlayer)->seek(10.0);

        expect(fn () => $this->bridge->assertSeeked(99.0))
            ->toThrow(AssertionFailedError::class, '10');
    });
});

describe('assertRateSet()', function () {
    it('passes when the speed was set to anything', function () {
        (new MediaPlayer)->setRate(1.5);

        $this->bridge->assertRateSet();
    });

    it('matches the exact speed', function () {
        (new MediaPlayer)->setRate(1.5);
        (new MediaPlayer)->setRate(2.0);

        $this->bridge->assertRateSet(2.0);
    });

    it('fails when the speed was never set', function () {
        expect(fn () => $this->bridge->assertRateSet())
            ->toThrow(AssertionFailedError::class);
    });

    it('fails when another speed was set, naming it', function () {
        (new MediaPlayer)->setRate(1.5);

        expect(fn () => $this->bridge->assertRateSet(2.0))
            ->toThrow(AssertionFailedError::class, '1.5');
    });
});

describe('play() options', function () {
    it('sends the speed, position, and sanitized headers with defaults', function () {
        (new MediaPlayer)->play('/tmp/a.wav');
        (new MediaPlayer)->play('/tmp/b.wav', [
            'rate' => 9.0,
            'position' => 12.5,
            'headers' => [
                'Referer' => 'https://example.com',
                '' => 'skip',
                'Host' => 'evil.example',
                'X-Bad' => "a\r\nb",
            ],
        ]);

        $calls = $this->bridge->callsTo('MediaPlayer.Play');

        expect($calls[0]['params'])->toMatchArray([
            'rate' => 1.0,
            'position' => 0.0,
            'headers' => [],
        ])
            ->and($calls[0]['params'])->not->toHaveKey('pip')
            ->and($calls[1]['params'])->toMatchArray([
                'rate' => 4.0,
                'position' => 12.5,
                'headers' => ['Referer' => 'https://example.com'],
            ])
            ->and($calls[1]['params'])->not->toHaveKey('pip');

        $this->bridge->assertPlayed('/tmp/b.wav', ['Referer' => 'https://example.com']);
    });

    it('asserts expected headers on assertPlayed()', function () {
        (new MediaPlayer)->play('https://example.com/stream.m3u8', [
            'headers' => ['Authorization' => 'Bearer tok', 'Referer' => 'https://example.com'],
        ]);

        $this->bridge->assertPlayed(
            'https://example.com/stream.m3u8',
            ['Referer' => 'https://example.com', 'Authorization' => 'Bearer tok']
        );
        $this->bridge->assertPlayed(
            expectedHeaders: ['Authorization' => 'Bearer tok', 'Referer' => 'https://example.com']
        );

        expect(fn () => $this->bridge->assertPlayed(
            'https://example.com/stream.m3u8',
            ['Authorization' => 'Bearer wrong']
        ))->toThrow(AssertionFailedError::class, 'Bearer wrong');
    });
});

describe('present() options and assertPresented()', function () {
    it('sends position, rate, sanitized headers, and pip defaulting to false', function () {
        (new MediaPlayer)->present('https://example.com/a.mp4');
        (new MediaPlayer)->present('https://example.com/b.m3u8', [
            'position' => 30.0,
            'rate' => 0.1,
            'pip' => true,
            'headers' => [
                'User-Agent' => 'App/1.0',
                'Range' => 'bytes=0-10',
                'Bad Name' => 'skip',
            ],
        ]);

        $calls = $this->bridge->callsTo('MediaPlayer.Present');

        expect($calls[0]['params'])->toMatchArray([
            'source' => 'https://example.com/a.mp4',
            'position' => 0.0,
            'rate' => 1.0,
            'headers' => [],
            'pip' => false,
        ])
            ->and($calls[1]['params'])->toMatchArray([
                'source' => 'https://example.com/b.m3u8',
                'position' => 30.0,
                'rate' => 0.25,
                'headers' => ['User-Agent' => 'App/1.0'],
                'pip' => true,
            ]);

        $this->bridge->assertPresented();
        $this->bridge->assertPresented('https://example.com/b.m3u8');
        $this->bridge->assertPresented('https://example.com/b.m3u8', ['User-Agent' => 'App/1.0']);
    });

    it('fails assertPresented() when nothing, a different source, or wrong headers were presented', function () {
        expect(fn () => $this->bridge->assertPresented())
            ->toThrow(AssertionFailedError::class);

        (new MediaPlayer)->present('https://example.com/actual.mp4', [
            'headers' => ['Referer' => 'https://example.com'],
        ]);

        expect(fn () => $this->bridge->assertPresented('https://example.com/expected.mp4'))
            ->toThrow(AssertionFailedError::class, 'actual.mp4');

        expect(fn () => $this->bridge->assertPresented(
            'https://example.com/actual.mp4',
            ['Referer' => 'https://wrong.example']
        ))->toThrow(AssertionFailedError::class, 'wrong.example');
    });
});

describe('assertPipStarted() and assertPipStopped()', function () {
    it('passes after startPip() and stopPip()', function () {
        (new MediaPlayer)->startPip();
        (new MediaPlayer)->stopPip();

        $this->bridge->assertPipStarted();
        $this->bridge->assertPipStopped();
    });

    it('fails when PiP was never started or stopped', function () {
        expect(fn () => $this->bridge->assertPipStarted())
            ->toThrow(AssertionFailedError::class);

        expect(fn () => $this->bridge->assertPipStopped())
            ->toThrow(AssertionFailedError::class);
    });
});

describe('assertNothingPlayed()', function () {
    it('passes when no play happened', function () {
        (new MediaPlayer)->getStatus();

        $this->bridge->assertNothingPlayed();
    });

    it('fails after a play', function () {
        (new MediaPlayer)->play('oops.mp3');

        expect(fn () => $this->bridge->assertNothingPlayed())
            ->toThrow(AssertionFailedError::class);
    });
});
