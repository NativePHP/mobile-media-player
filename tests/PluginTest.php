<?php

use Native\Mobile\Edge\CallbackRegistry;
use NativePHP\MediaPlayer\Elements\VideoPlayer;
use NativePHP\MediaPlayer\MediaPlayer;

beforeEach(function () {
    $this->pluginPath = dirname(__DIR__);
    $this->manifestPath = $this->pluginPath.'/nativephp.json';
});

describe('Plugin Manifest', function () {
    it('has a valid nativephp.json file', function () {
        expect(file_exists($this->manifestPath))->toBeTrue();

        $content = file_get_contents($this->manifestPath);
        $manifest = json_decode($content, true);

        expect(json_last_error())->toBe(JSON_ERROR_NONE);
    });

    it('has required fields', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);

        expect($manifest)->toHaveKeys(['namespace', 'bridge_functions', 'components']);
        expect($manifest['namespace'])->toBe('MediaPlayer');
    });

    it('has valid bridge functions', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);

        expect($manifest['bridge_functions'])->toBeArray();
        expect($manifest['bridge_functions'])->toHaveCount(11);

        foreach ($manifest['bridge_functions'] as $function) {
            expect($function)->toHaveKeys(['name', 'android', 'ios']);
        }
    });

    it('registers all expected bridge function names', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);
        $names = array_column($manifest['bridge_functions'], 'name');

        expect($names)->toContain('MediaPlayer.Play');
        expect($names)->toContain('MediaPlayer.Pause');
        expect($names)->toContain('MediaPlayer.Resume');
        expect($names)->toContain('MediaPlayer.Stop');
        expect($names)->toContain('MediaPlayer.Seek');
        expect($names)->toContain('MediaPlayer.SetVolume');
        expect($names)->toContain('MediaPlayer.SetRate');
        expect($names)->toContain('MediaPlayer.GetStatus');
        expect($names)->toContain('MediaPlayer.Present');
        expect($names)->toContain('MediaPlayer.StartPip');
        expect($names)->toContain('MediaPlayer.StopPip');
    });

    it('registers the video_player component', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);
        $component = collect($manifest['components'])->firstWhere('type', 'video_player');

        expect($component)->not->toBeNull();
        expect($component['element'])->toBe('NativePHP\\MediaPlayer\\Elements\\VideoPlayer');
        expect($component['blade'])->toBe('NativePHP\\MediaPlayer\\Components\\VideoPlayer');
        expect($component)->toHaveKeys(['android_renderer', 'ios_renderer', 'self_closing']);
        expect($component['self_closing'])->toBeTrue();
    });

    it('registers the animated_image component', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);
        $component = collect($manifest['components'])->firstWhere('type', 'animated_image');

        expect($component)->not->toBeNull();
        expect($component['element'])->toBe('NativePHP\\MediaPlayer\\Elements\\AnimatedImage');
        expect($component['blade'])->toBe('NativePHP\\MediaPlayer\\Components\\AnimatedImage');
        expect($component['android_renderer'])->toBe('com.nativephp.plugins.media_player.ui.AnimatedImageRenderer');
        expect($component['ios_renderer'])->toBe('MediaPlayerAnimatedImageRenderer');
        expect($component['self_closing'])->toBeTrue();
    });

    it('pulls in the Coil GIF decoder and Media3 HLS/OkHttp dependencies for Android', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);
        $deps = $manifest['android']['dependencies']['implementation'];

        // Core ships coil-compose but not the animated decoder, so without
        // this dependency animated_image would render a still first frame.
        expect($deps)->toContain('io.coil-kt.coil3:coil-gif:3.1.0');
        expect($deps)->toContain('androidx.media3:media3-exoplayer:1.5.1');
        expect($deps)->toContain('androidx.media3:media3-exoplayer-hls:1.5.1');
        expect($deps)->toContain('androidx.media3:media3-datasource:1.5.1');
        expect($deps)->toContain('androidx.media3:media3-datasource-okhttp:1.5.1');
        expect($deps)->toContain('androidx.media3:media3-ui:1.5.1');
        expect($deps)->toContain('com.squareup.okhttp3:okhttp:4.12.0');
    });

    it('does not declare hooks or iOS background modes', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);

        expect($manifest)->not->toHaveKey('hooks');
        expect($manifest['ios'])->not->toHaveKey('background_modes');
    });

    it('declares the PiP-capable fullscreen player activity in AndroidManifest.xml without duplicating it in nativephp.json', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);
        $jsonActivities = $manifest['android']['activities'] ?? [];
        $duplicate = collect($jsonActivities)
            ->firstWhere('name', 'com.nativephp.plugins.media_player.FullscreenPlayerActivity');

        expect($duplicate)->toBeNull();

        $androidManifest = $this->pluginPath.'/resources/android/AndroidManifest.xml';
        expect(file_exists($androidManifest))->toBeTrue();

        $xml = file_get_contents($androidManifest);
        expect($xml)->toContain('android:name="com.nativephp.plugins.media_player.FullscreenPlayerActivity"')
            ->and($xml)->toContain('android:theme="@style/Theme.AppCompat.NoActionBar"')
            ->and($xml)->toContain('android:configChanges="screenSize|smallestScreenSize|screenLayout|orientation|keyboardHidden|uiMode|colorMode|fontScale|density"')
            ->and($xml)->toContain('android:supportsPictureInPicture="true"')
            ->and($xml)->toContain('android:exported="false"');

        // Verify extraction matches AndroidPluginCompiler::extractManifestEntries()
        expect(preg_match('/<application[^>]*>(.*?)<\/application>/s', $xml, $appBlock))->toBe(1);
        preg_match_all(
            '/<(activity|service|receiver|provider)[^>]*>.*?<\/\1>|<(activity|service|receiver|provider)[^>]*\/>/s',
            $appBlock[1],
            $matches
        );

        expect($matches[0])->toHaveCount(1)
            ->and($matches[0][0])->toContain('com.nativephp.plugins.media_player.FullscreenPlayerActivity')
            ->and($matches[0][0])->toContain('android:supportsPictureInPicture="true"')
            ->and($matches[0][0])->toContain('smallestScreenSize|screenLayout');
    });

    it('ships a renderer file for every component on both platforms', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);
        $root = dirname($this->manifestPath);

        foreach ($manifest['components'] as $component) {
            $ios = $root.'/resources/ios/'.$component['ios_renderer'].'.swift';
            $kotlin = $root.'/resources/android/ui/'.class_basename(str_replace('.', '\\', $component['android_renderer'])).'.kt';

            expect(file_exists($ios))->toBeTrue("Missing iOS renderer for {$component['type']}: {$ios}");
            expect(file_exists($kotlin))->toBeTrue("Missing Android renderer for {$component['type']}: {$kotlin}");
        }
    });

    it('registers events', function () {
        $manifest = json_decode(file_get_contents($this->manifestPath), true);

        expect($manifest['events'])->toContain('NativePHP\\MediaPlayer\\Events\\PlaybackEnded');
        expect($manifest['events'])->toContain('NativePHP\\MediaPlayer\\Events\\PlaybackError');
    });
});

describe('Native Code', function () {
    it('has Android Kotlin files', function () {
        expect(file_exists($this->pluginPath.'/resources/android/MediaPlayerManager.kt'))->toBeTrue();
        expect(file_exists($this->pluginPath.'/resources/android/MediaPlayerFunctions.kt'))->toBeTrue();
        expect(file_exists($this->pluginPath.'/resources/android/FullscreenPlayerActivity.kt'))->toBeTrue();
        expect(file_exists($this->pluginPath.'/resources/android/ui/VideoPlayerRenderer.kt'))->toBeTrue();
    });

    it('has iOS Swift files', function () {
        expect(file_exists($this->pluginPath.'/resources/ios/MediaPlayerManager.swift'))->toBeTrue();
        expect(file_exists($this->pluginPath.'/resources/ios/MediaPlayerFunctions.swift'))->toBeTrue();
        expect(file_exists($this->pluginPath.'/resources/ios/MediaPlayerVideoRenderer.swift'))->toBeTrue();
    });

    it('declares Kotlin packages matching the manifest', function () {
        $functions = file_get_contents($this->pluginPath.'/resources/android/MediaPlayerFunctions.kt');
        $renderer = file_get_contents($this->pluginPath.'/resources/android/ui/VideoPlayerRenderer.kt');

        expect($functions)->toContain('package com.nativephp.plugins.media_player');
        expect($renderer)->toContain('package com.nativephp.plugins.media_player.ui');
    });
});

describe('PHP Classes', function () {
    it('has service provider', function () {
        $file = $this->pluginPath.'/src/MediaPlayerServiceProvider.php';
        expect(file_exists($file))->toBeTrue();
    });

    it('has facade', function () {
        $file = $this->pluginPath.'/src/Facades/MediaPlayer.php';
        expect(file_exists($file))->toBeTrue();
    });

    it('has main implementation class', function () {
        $file = $this->pluginPath.'/src/MediaPlayer.php';
        expect(file_exists($file))->toBeTrue();
    });

    it('has VideoPlayer element', function () {
        $file = $this->pluginPath.'/src/Elements/VideoPlayer.php';
        expect(file_exists($file))->toBeTrue();
    });

    it('has VideoPlayer blade component', function () {
        $file = $this->pluginPath.'/src/Components/VideoPlayer.php';
        expect(file_exists($file))->toBeTrue();
    });

    it('has PlaybackEnded event', function () {
        $file = $this->pluginPath.'/src/Events/PlaybackEnded.php';
        expect(file_exists($file))->toBeTrue();
    });

    it('has PlaybackError event', function () {
        $file = $this->pluginPath.'/src/Events/PlaybackError.php';
        expect(file_exists($file))->toBeTrue();
    });
});

describe('Composer Configuration', function () {
    it('has valid composer.json', function () {
        $composerPath = $this->pluginPath.'/composer.json';
        expect(file_exists($composerPath))->toBeTrue();

        $content = file_get_contents($composerPath);
        $composer = json_decode($content, true);

        expect(json_last_error())->toBe(JSON_ERROR_NONE);
        expect($composer['type'])->toBe('nativephp-plugin');
        expect($composer['name'])->toBe('nativephp/mobile-media-player');
        expect($composer['extra']['laravel']['providers'])
            ->toContain('NativePHP\\MediaPlayer\\MediaPlayerServiceProvider');
    });
});

describe('MediaPlayer', function () {
    it('returns an idle status by default off-device', function () {
        require_once $this->pluginPath.'/src/MediaPlayer.php';

        $status = (new MediaPlayer)->getStatus();

        expect($status)->toBe([
            'state' => 'idle',
            'position' => 0.0,
            'duration' => 0.0,
            'source' => null,
        ]);
    });

    it('reports failure when the bridge is unavailable', function () {
        require_once $this->pluginPath.'/src/MediaPlayer.php';

        $player = new MediaPlayer;

        expect($player->play('https://example.com/video.mp4'))->toBeFalse();
        expect($player->present('https://example.com/video.mp4'))->toBeFalse();
        expect($player->startPip())->toBeFalse();
        expect($player->stopPip())->toBeFalse();
    });

    it('accepts a start position when presenting', function () {
        require_once $this->pluginPath.'/src/MediaPlayer.php';

        expect((new MediaPlayer)->present('https://example.com/video.mp4', ['position' => 42.5]))->toBeFalse();
    });
});

describe('Header sanitization', function () {
    it('preserves valid headers and casts scalar and Stringable values', function () {
        $token = new class implements Stringable
        {
            public function __toString(): string
            {
                return " \tabc-123\t ";
            }
        };

        $clean = MediaPlayer::sanitizeHeaders([
            'Authorization' => 'Bearer tok',
            'Referer' => 'https://example.com',
            'Origin' => 'https://example.com',
            'Cookie' => 'session=xyz',
            'User-Agent' => 'MyApp/1.0',
            'X-Custom-Token' => $token,
            'X-Num' => 42,
            'X-Tab' => "a\tb",
        ]);

        expect($clean)->toBe([
            'Authorization' => 'Bearer tok',
            'Referer' => 'https://example.com',
            'Origin' => 'https://example.com',
            'Cookie' => 'session=xyz',
            'User-Agent' => 'MyApp/1.0',
            'X-Custom-Token' => 'abc-123',
            'X-Num' => '42',
            'X-Tab' => "a\tb",
        ]);
    });

    it('drops CRLF injection, control chars, non-ASCII, and invalid UTF-8 values', function () {
        $clean = MediaPlayer::sanitizeHeaders([
            'X-CRLF' => "a\r\nCookie: b",
            'X-CR' => "a\rb",
            'X-LF' => "a\nb",
            'X-Nul' => "a\0b",
            'X-Ctrl' => "a\x1fb",
            'X-Del' => "a\x7fb",
            'X-NonAscii' => 'café',
            'X-InvalidUtf8' => "\xFF\xFE",
            'X-Array' => ['nested'],
            'X-Null' => null,
            'X-Valid' => 'ok',
        ]);

        expect($clean)->toBe(['X-Valid' => 'ok']);
    });

    it('drops invalid header names and forbidden transport headers case-insensitively', function () {
        $clean = MediaPlayer::sanitizeHeaders([
            '' => 'empty',
            'Bad Name' => 'space',
            'Bad:Name' => 'colon',
            ' Leading' => 'leading-space',
            'Trailing ' => 'trailing-space',
            "X-Newline\r\n" => 'crlf-name',
            "X-LfName\n" => 'lf-name',
            "Host\n" => 'lf-host',
            0 => 'numeric-key',
            'Host' => 'evil.example',
            'host' => 'evil.example',
            'Range' => 'bytes=0-1',
            'Content-Length' => '99',
            'Connection' => 'close',
            'Transfer-Encoding' => 'chunked',
            'Accept-Encoding' => 'identity',
            'referer' => 'https://first.example',
            'Referer' => 'https://second.example',
            'X-Safe' => 'kept',
        ]);

        expect($clean)->toBe([
            'Referer' => 'https://second.example',
            'X-Safe' => 'kept',
        ]);
    });

    it('returns an empty array for non-array header inputs', function () {
        expect(MediaPlayer::sanitizeHeaders(null))->toBe([])
            ->and(MediaPlayer::sanitizeHeaders('Referer: https://example.com'))->toBe([]);
    });
});

describe('VideoPlayer element serialization', function () {
    it('serializes headers as JSON strings and clamps rate', function () {
        $registry = new CallbackRegistry;

        $el = VideoPlayer::make('https://example.com/master.m3u8')
            ->rate(8.0)
            ->headers([
                'Referer' => 'https://example.com',
                '' => 'ignored',
                'Host' => 'blocked.example',
                'X-Inject' => "bad\r\nHeader: 1",
                'X-Num' => 42,
            ]);

        $props = $el->toArray($registry)['props'];

        expect($props['rate'])->toBe(4.0)
            ->and($props)->not->toHaveKey('pip')
            ->and($props['headers'])->toBe('{"Referer":"https://example.com","X-Num":"42"}');
    });

    it('omits empty headers prop and parses JSON attribute strings', function () {
        $registry = new CallbackRegistry;

        $el = VideoPlayer::make('https://example.com/video.mp4');
        $el->applyAttributes([
            'rate' => '0.1',
            'headers' => '{"Authorization":"Bearer tok"}',
        ]);

        $props = $el->toArray($registry)['props'];
        expect($props['rate'])->toBe(0.25)
            ->and($props)->not->toHaveKey('pip')
            ->and($props['headers'])->toBe('{"Authorization":"Bearer tok"}');

        $el->headers([]);
        $propsAfterClear = $el->toArray($registry)['props'];
        expect($propsAfterClear)->not->toHaveKey('headers');
    });

    it('unsets headers prop instead of storing false on invalid UTF-8 or rejected headers', function () {
        $registry = new CallbackRegistry;

        $el = VideoPlayer::make('https://example.com/video.mp4')
            ->headers(['Referer' => 'https://example.com']);

        $el->headers(['X-Bad' => "\xFF\xFE"]);
        $props = $el->toArray($registry)['props'];

        expect($props)->not->toHaveKey('headers');
    });

    it('ignores invalid JSON strings for headers attribute', function () {
        $registry = new CallbackRegistry;

        $el = VideoPlayer::make('https://example.com/video.mp4');
        $el->applyAttributes([
            'headers' => '{bad json',
        ]);

        $props = $el->toArray($registry)['props'];
        expect($props)->not->toHaveKey('headers')
            ->and($props)->not->toHaveKey('pip');
    });

    it('serializes the pip prop via fluent method and attributes', function () {
        $registry = new CallbackRegistry;

        $enabled = VideoPlayer::make('https://example.com/video.mp4')->pip();
        expect($enabled->toArray($registry)['props']['pip'])->toBeTrue();

        $disabled = VideoPlayer::make('https://example.com/video.mp4')->pip(false);
        expect($disabled->toArray($registry)['props']['pip'])->toBeFalse();

        $fromAttrTrue = VideoPlayer::make('https://example.com/video.mp4');
        $fromAttrTrue->applyAttributes(['pip' => 'true']);
        expect($fromAttrTrue->toArray($registry)['props']['pip'])->toBeTrue();

        $fromAttrFalse = VideoPlayer::make('https://example.com/video.mp4');
        $fromAttrFalse->applyAttributes(['pip' => 'false']);
        expect($fromAttrFalse->toArray($registry)['props']['pip'])->toBeFalse();
    });
});
