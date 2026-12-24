# Media Player Plugin for NativePHP Mobile

Audio/video playback for NativePHP Mobile: a shared background player driven from PHP, a full-screen system player, and inline `<video-player>` and `<animated-image>` elements for native (Edge) views.

## Overview

The plugin provides three ways to play media:

- **Shared player** — `MediaPlayer::play()` plays audio or video sources app-wide (AVPlayer on iOS, Media3 `ExoPlayer` on Android — enabling HLS `.m3u8`, custom HTTP headers, and Android audio focus handling) with pause/resume/seek/volume/rate control from PHP.
- **Full-screen presentation** — `MediaPlayer::present()` opens the system player UI (AVPlayerViewController on iOS, a full-screen Media3 player on Android); the video keeps its shape in either orientation, and the user closes it with the player's close button or Back. It can start part-way through, and reports where the viewer stopped when it closes, so you can resume next time.
- **Inline `<video-player>` element** — a video surface for native UI views, rendered as SwiftUI `VideoPlayer` (AVKit) on iOS and a Media3 `PlayerView` inside Compose on Android.
- **Inline `<animated-image>` element** — animated GIF / APNG / WebP, rendered through ImageIO on iOS and Coil's animated decoder on Android. Costs no playback session, so a list can hold many at once.

## Installation

```shell
composer require nativephp/mobile-media-player
```

Don't forget to register the plugin:

```shell
php artisan native:plugin:register nativephp/mobile-media-player
```

## Usage

### Shared player (PHP)

```php
use NativePHP\MediaPlayer\Facades\MediaPlayer;

// Play a bundled file, storage path, or URL
MediaPlayer::play(storage_path('app/theme.mp3'));

// With options
MediaPlayer::play('https://example.com/stream.mp3', [
    'loop' => true,
    'volume' => 0.5,
    'rate' => 1.25,
    'position' => 10.0,
    'headers' => ['Referer' => 'https://example.com'],
]);

// Transport controls
MediaPlayer::pause();
MediaPlayer::resume();
MediaPlayer::seek(42.5);        // seconds
MediaPlayer::setVolume(0.8);    // 0.0 – 1.0
MediaPlayer::setRate(1.5);      // 0.25 – 4.0
MediaPlayer::stop();            // stops and releases the player

// Poll playback state
$status = MediaPlayer::getStatus();
// ['state' => 'playing', 'position' => 12.3, 'duration' => 180.0, 'source' => '...']
```

`play()` and `present()` return `false` when the source can't be started (or when
running outside the native runtime).

### Custom HTTP headers

Pass `headers` to `play()`, `present()`, or `<video-player>` (as a PHP array or
JSON object string) to send custom HTTP request headers for protected streams.

Header names are validated as RFC 9110 HTTP tokens, and transport-managed headers
(`Host`, `Connection`, `Content-Length`, `Transfer-Encoding`, `Range`,
`Accept-Encoding`) are dropped case-insensitively. Values must be valid ASCII
(no CR, LF, NUL, other control characters except horizontal tab, DEL, or
non-ASCII / invalid UTF-8 bytes); leading and trailing spaces and tabs are trimmed.

Credential scoping differs by header type and platform:

- Sensitive headers (`Authorization`, `Cookie`, `Proxy-Authorization`) are scoped
  to the video `src` origin (same scheme, host, and port, or a same-host
  `http` -> `https` upgrade on default ports) on Android video requests and on
  remote `poster` requests on both platforms.
- On iOS video playback, `Cookie` is scoped to the `src` host via
  `AVURLAssetHTTPCookiesKey` and `User-Agent` uses `AVURLAssetHTTPUserAgentKey`,
  while remaining headers (including `Authorization`) use `AVURLAsset`'s
  undocumented `AVURLAssetHTTPHeaderFieldsKey` option and may be forwarded by
  `AVPlayer` to other hosts, either through a redirect or a multi-host HLS
  playlist (prefer cookies or signed URLs for cross-host streams on iOS).
- Non-sensitive headers (`Referer`, `Origin`, `User-Agent`, and custom headers
  such as `X-Custom-*`) are sent to all hosts; avoid putting secrets in custom
  header names on multi-host streams.
- The web target (`<video>`) ignores `headers`.

### Full-screen system player

```php
MediaPlayer::present(storage_path('app/videos/intro.mp4'));

// Start part-way through, e.g. where the viewer left off last time
MediaPlayer::present($url, ['position' => 312.5]);

// Enable Picture-in-Picture (iOS and Android 8.0+; requires iOS opt-in below)
MediaPlayer::present($url, ['pip' => true]);
```

**Options**

| Option | Type | Default | Description |
| --- | --- | --- | --- |
| `position` | `float` | `0` | Seconds into the video to start at. Negative values start at the beginning. |
| `rate` | `float` | `1.0` | Playback speed clamped to `0.25`–`4.0`. |
| `headers` | `array<string, string>` | `[]` | Custom HTTP headers sent when fetching the source (see [Custom HTTP headers](#custom-http-headers)). |
| `pip` | `bool` | `false` | Allow Picture-in-Picture on iOS and Android 8.0+ (see [Picture-in-Picture](#picture-in-picture)). |

When the player closes, `PresentedPlayerClosed` fires with where the viewer
stopped, how long the video is, and whether it played to the end. Together
with `position`, that's all you need to resume:

```php
use Illuminate\Support\Facades\Cache;
use Native\Mobile\Attributes\OnNative;
use NativePHP\MediaPlayer\Events\PresentedPlayerClosed;
use NativePHP\MediaPlayer\Facades\MediaPlayer;

public function watch(): void
{
    MediaPlayer::present($this->video->url, [
        'position' => Cache::get("resume.{$this->video->id}", 0),
    ]);
}

#[OnNative(PresentedPlayerClosed::class)]
public function closed(string $source, float $position, float $duration, bool $finished): void
{
    Cache::forever("resume.{$this->video->id}", $finished ? 0 : $position);
}
```

The event fires once per `present()`.

### Picture-in-Picture

Picture-in-Picture (PiP) is strictly opt-in and defaults to `false`:

- **Full-screen player (iOS & Android 8.0+):** pass `'pip' => true` to `MediaPlayer::present($url, ['pip' => true])`. When `'pip' => false` (the default), backgrounding `present()` on Android pauses playback without closing the activity.
- **Inline `<video-player>` (iOS only):** add `pip` to `<video-player :src="$url" pip />`. On Android, inline Compose surfaces share `MainActivity` with the rest of the app UI, so Android PiP is scoped to `MediaPlayer::present()`.

#### iOS opt-in setup

iOS requires the `audio` background mode for Picture-in-Picture. This plugin intentionally does **not** force `UIBackgroundModes` in `nativephp.json`, so apps that do not use PiP avoid App Store Guideline 2.5.4 rejections. To enable PiP on iOS, opt in through your app's `config/nativephp.php`:

```php
// config/nativephp.php
'permissions' => [
    'UIBackgroundModes' => ['audio'],
],
```

At runtime on iOS, PiP is only enabled when `Info.plist` includes `audio` in `UIBackgroundModes`. Two side effects to note:

1. Enabling `UIBackgroundModes: ['audio']` also lets headless `MediaPlayer::play()` continue playing audio when the app moves to the background.
2. Removing a merged `UIBackgroundModes` entry later requires a clean `php artisan native:install ios` rebuild.

#### Controlling PiP from PHP

```php
MediaPlayer::startPip();
MediaPlayer::stopPip();
```

- `startPip()` enters PiP programmatically on Android `present()` (`'pip' => true`) and on iOS bare `<video-player :controls="false" pip />` surfaces. On iOS `AVPlayerViewController` (`present()` and `controls=true` `<video-player>`), PiP starts via Apple's native PiP button or by swiping home.
- `stopPip()` stops active PiP: on an iOS inline `<video-player>` it exits PiP back inline (pausing playback if called while the app is not active in the foreground); on a presented full-screen player (`MediaPlayer::present()`) on **both** iOS and Android it closes the PiP player and fires `PresentedPlayerClosed` with the viewer's position.

### Inline video in native views

```blade
<video-player :src="$video['path']" controls class="w-full aspect-video rounded-2xl"/>
```

Attributes:

| Attribute  | Default | Description |
|------------|---------|-------------|
| `src`      | —       | File path or URL |
| `controls` | `true`  | Show native transport chrome |
| `autoplay` | `false` | Play while the surface is on screen (see below) |
| `loop`     | `false` | Restart when playback ends |
| `muted`    | `false` | Start muted |
| `fit`      | `1`     | How the frame fits the surface: `1` contain, `2` cover, `3` fill. The `object-contain`, `object-cover` and `object-fill` classes set it too |
| `poster`   | —       | Image (URL or path) shown until the player has a frame to draw, fitted like the video |
| `rate`     | —       | Optional playback speed clamped to `0.25`–`4.0` |
| `headers`  | —       | Array (PHP) or JSON object string of custom HTTP request headers (see [Custom HTTP headers](#custom-http-headers)) |
| `pip`      | `false` | **iOS only:** enable Picture-in-Picture (see [Picture-in-Picture](#picture-in-picture)). Android inline Compose surfaces share `MainActivity`, so Android PiP is scoped to `MediaPlayer::present()` |

Sizing follows the element's layout props (`width`/`height`/`aspect` classes), like `Image`.

Each surface owns its own player, prepared as soon as the surface exists. With
`autoplay` it plays while at least 45% of it is inside its scroll view and
pauses below that, rewinding only once it is fully off screen. Outside a scroll
view it counts as visible and just plays. That is all a swipe feed needs: the
page on screen plays, its neighbours sit buffered and silent, and the hand-off
happens at the crossover. Pair it with mobile-ui's `<native:pager>` for the
TikTok-style feed.

The surface on screen is the one the `MediaPlayer` facade drives, so
`MediaPlayer::pause()` from a tap handler pauses the video the user is looking
at without naming it. With a `poster` and `controls=false`, the first play waits
until the layer holds a frame, so the still never cuts to a clip already in
motion.

With `controls=false` you get a bare video surface — overlay your own Element UI
and drive playback through the `MediaPlayer` facade:

```blade
<stack class="w-full h-full">
    <video-player :src="$src" poster="{{ $poster }}" :controls="false" autoplay muted loop class="w-full h-full object-cover"/>
    <button @tap="togglePlayback" icon="pause.fill" class="absolute bottom-2 right-2"/>
</stack>
```

### Animated images in native views

Core's `image` element shows only the first frame of an animated file — SwiftUI's
`AsyncImage` and Coil's default decoders both stop there. `<animated-image>` animates it:

```blade
<animated-image :src="$gif['url']" :fit="2" alt="{{ $gif['title'] }}" class="w-full h-48 rounded-2xl"/>
```

| Attribute | Default | Notes |
|---|---|---|
| `src` | — | URL or local path (GIF, APNG, animated WebP) |
| `fit` | `1` | Same mapping as `image`: 0/1 fit, 2 fill and crop, 3 stretch |
| `alt` | — | Labelled images are meaningful to screen readers; unlabelled ones stay decorative |
| `autoplay` | `true` | When false, renders the still first frame |
| `loop` | `true` | iOS only — Android honours the loop count baked into the file |

**Reach for this rather than `video-player` whenever several animations share a
screen.** Playback surfaces are scarce: iOS shares a single `AVPlayer`, so a second
`video-player` tears the first one down, and Android runs out of hardware decoders
after a handful. Animated images decode to ordinary bitmaps and have no such ceiling.
Use `video-player` for video with audio and transport controls.

### Building the elements from PHP

```php
use NativePHP\MediaPlayer\Elements\AnimatedImage;
use NativePHP\MediaPlayer\Elements\VideoPlayer;

VideoPlayer::make($path)
    ->controls(false)
    ->autoplay()
    ->loop()
    ->muted()
    ->fit(2)
    ->poster($posterUrl);

AnimatedImage::make($url)
    ->fit(2)
    ->alt('A dancing cat')
    ->loop();
```

## Events

### `PlaybackEnded`

Fired when the shared player reaches the end of the source.

**Payload:** `string $source`

```php
use Native\Mobile\Attributes\OnNative;
use NativePHP\MediaPlayer\Events\PlaybackEnded;

#[OnNative(PlaybackEnded::class)]
public function handlePlaybackEnded(string $source)
{
    $this->playNext();
}
```

### `PlaybackError`

Fired when the shared player fails to load or play a source.

**Payload:** `string $source`, `string $message`

```php
use Native\Mobile\Attributes\OnNative;
use NativePHP\MediaPlayer\Events\PlaybackError;

#[OnNative(PlaybackError::class)]
public function handlePlaybackError(string $source, string $message)
{
    $this->status = "Playback failed: {$message}";
}
```

### `PresentedPlayerClosed`

Fired when the full-screen player opened by `present()` closes, whether the
viewer dismissed it or the video finished. See
[Full-screen system player](#full-screen-system-player) for resuming with it.

**Payload:** `string $source`, `float $position`, `float $duration` (seconds; `0`
when unknown), `bool $finished`

```php
use Native\Mobile\Attributes\OnNative;
use NativePHP\MediaPlayer\Events\PresentedPlayerClosed;

#[OnNative(PresentedPlayerClosed::class)]
public function saveProgress(string $source, float $position, float $duration, bool $finished)
{
    $this->resumeAt = $finished ? 0 : $position;
}
```

## Status values

`MediaPlayer::getStatus()['state']` is one of: `idle`, `playing`, `paused`.

## Testing

The plugin extends the NativePHP testing suite with playback-specific helpers, so your app tests can fake and assert media activity without knowing any bridge internals:

```php
use Native\Mobile\Testing\Native;

it('plays the selected track', function () {
    Native::fakeBridge();

    Native::test(NowPlaying::class)
        ->tap('Play')
        ->assertPlayed('https://example.com/stream.mp3');
});

it('shows where playback is', function () {
    Native::fakeBridge()->withPlaybackStatus('playing', position: 12.0, duration: 180.0);

    Native::test(NowPlaying::class)
        ->call('refresh')
        ->assertSee('0:12 / 3:00');
});

it('pauses, seeks, and stops', function () {
    Native::fakeBridge();

    Native::test(NowPlaying::class)
        ->tap('Pause')->assertPaused()
        ->tap('Skip forward')->assertSeeked(30.0)
        ->tap('Stop')->assertStopped();
});
```

### Helpers

- `withPlaybackStatus(string $state = 'playing', float $position = 0.0, float $duration = 0.0, ?string $source = null)` — script the status `getStatus()` reports. `$state` is one of `idle`, `playing`, `paused`.
- `assertPlayed(?string $source = null, ?array $expectedHeaders = null)` — assert playback was started, optionally matching `$source` (a path or URL) and sanitized `$expectedHeaders`.
- `assertPresented(?string $source = null, ?array $expectedHeaders = null)` — assert the full-screen player was presented, optionally matching `$source` and sanitized `$expectedHeaders`.
- `assertPaused()` — assert playback was paused.
- `assertStopped()` — assert playback was stopped and the player released.
- `assertSeeked(?float $to = null)` — assert a seek happened, or to exactly `$to` seconds when given.
- `assertPipStarted()` — assert `MediaPlayer::startPip()` was called.
- `assertPipStopped()` — assert `MediaPlayer::stopPip()` was called.
- `assertNothingPlayed()` — assert no playback was started.

The helpers are available on `Native::fakeBridge()` and chain directly off `Native::test(...)`. They register automatically while running tests (requires a core with a macroable FakeBridge; on older cores they simply don't register).

## Platform Support

- **iOS:** 16.0+ (AVPlayer / AVKit; ImageIO for `animated-image`).
- **Android:** API 26+ (Media3 `ExoPlayer` / Media3 `PlayerView`; Coil `AnimatedImageDecoder` on API 28+, `GifDecoder` below). Headless playback uses Media3 `ExoPlayer`, enabling HLS `.m3u8`, custom HTTP headers, and Android audio focus handling.

## Notes

- One shared player: calling `play()` replaces whatever is currently playing. This
  applies to `<video-player>` too — only one video surface can play at a time, which
  is why `<animated-image>` exists for looping imagery in lists.
- Both elements render on the web target as `<video>` and `<img>` respectively.
- Remote URLs require network access; local paths must be readable by the app
  (e.g. `storage_path()` or bundled assets).
- No runtime permissions are required.
