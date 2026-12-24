## nativephp/media-player

Media player plugin for NativePHP Mobile: shared audio/video playback, full-screen presentation, and an inline `<video-player>` element for native (Edge) views.

### Shared Player (PHP)

One app-wide player (AVPlayer on iOS, Media3 `ExoPlayer` on Android — enabling HLS `.m3u8`, custom HTTP headers, and Android audio focus handling). `play()` replaces whatever is currently playing.

@verbatim
<code-snippet name="Playing Media" lang="php">
use NativePHP\MediaPlayer\Facades\MediaPlayer;

// File path or URL; returns false if the source can't start
MediaPlayer::play(storage_path('app/theme.mp3'), [
    'loop' => true,
    'volume' => 0.5,
    'rate' => 1.0,
    'position' => 0.0,
    'headers' => ['Referer' => 'https://example.com'],
]);

MediaPlayer::pause();
MediaPlayer::resume();
MediaPlayer::seek(42.5);      // seconds
MediaPlayer::setVolume(0.8);  // 0.0 - 1.0
MediaPlayer::setRate(1.5);    // 0.25 - 4.0
MediaPlayer::stop();          // stop and release

$status = MediaPlayer::getStatus();
// ['state' => 'playing'|'paused'|'idle', 'position' => float, 'duration' => float, 'source' => ?string]
</code-snippet>
@endverbatim

### Full-Screen System Player

@verbatim
<code-snippet name="Full-Screen Playback" lang="php">
use NativePHP\MediaPlayer\Facades\MediaPlayer;

// AVPlayerViewController (iOS) / full-screen activity (Android); user dismisses natively
MediaPlayer::present(storage_path('app/videos/intro.mp4'), [
    'position' => 0.0,
    'rate' => 1.0,
    'headers' => ['Referer' => 'https://example.com'],
    'pip' => false, // true to enable PiP (iOS and Android 8.0+)
]);

MediaPlayer::startPip();
MediaPlayer::stopPip();
</code-snippet>
@endverbatim

### Picture-in-Picture

- Opt-in (`false` by default). On `MediaPlayer::present($url, ['pip' => true])` it works on iOS and Android 8.0+. On `<video-player :src="$url" pip />` it is **iOS-only** because Android inline Compose surfaces share `MainActivity` with the app UI (Android PiP is scoped to `MediaPlayer::present()`).
- **iOS opt-in setup:** the plugin does not force `UIBackgroundModes` (avoiding App Store Guideline 2.5.4 issues). Apps enabling PiP on iOS must add `'permissions' => ['UIBackgroundModes' => ['audio']]` in `config/nativephp.php`. Side effects: headless `MediaPlayer::play()` can also continue in the background, and removing the merged entry later requires a clean `php artisan native:install ios` rebuild. At runtime on iOS, PiP is only enabled when `Info.plist` includes `audio` in `UIBackgroundModes`.
- `startPip()` enters PiP programmatically on Android `present()` (`pip: true`) and on iOS bare `<video-player :controls="false" pip />` surfaces (on iOS `AVPlayerViewController`, i.e. `present()` and `controls=true` `<video-player>`, PiP starts via Apple's native PiP button or swiping home).
- `stopPip()` exits PiP back inline on an iOS inline `<video-player>`, and closes a presented full-screen player (`MediaPlayer::present()`) on both iOS and Android while firing `PresentedPlayerClosed` with the viewer's position.
- Test helpers: `assertPipStarted()` and `assertPipStopped()`.

### Inline Video Element (native/Edge views)

@verbatim
<code-snippet name="Video Player Element" lang="blade">
<video-player :src="$video['path']" controls class="w-full aspect-video rounded-2xl"/>

{{-- Bare surface: overlay your own UI, drive via the MediaPlayer facade --}}
<video-player :src="$src" :controls="false" autoplay muted class="w-full h-full"/>
</code-snippet>
@endverbatim

Attributes: `src` (path/URL), `controls` (default true), `autoplay` (default false), `loop` (default false), `muted` (default false), `pip` (default false, iOS-only), `rate` (`0.25`–`4.0`), `headers` (array or JSON object string). Sizing follows layout classes (`w-*`/`h-*`/`aspect-*`) like `Image`.

### Handling Playback Events

@verbatim
<code-snippet name="Playback Events" lang="php">
use Native\Mobile\Attributes\OnNative;
use NativePHP\MediaPlayer\Events\PlaybackEnded;
use NativePHP\MediaPlayer\Events\PlaybackError;

#[OnNative(PlaybackEnded::class)]
public function handlePlaybackEnded(string $source)
{
    $this->playNext();
}

#[OnNative(PlaybackError::class)]
public function handlePlaybackError(string $source, string $message)
{
    $this->status = "Playback failed: {$message}";
}
</code-snippet>
@endverbatim

### Notes

- **iOS:** 16.0+ · **Android:** API 26+ · no runtime permissions required
- Android headless playback uses Media3 `ExoPlayer` (enabling HLS `.m3u8`, custom HTTP headers, and Android audio focus handling)
- Header scoping: sensitive headers (`Authorization`, `Cookie`, `Proxy-Authorization`) are scoped to the video `src` origin (same scheme/host/port, or same-host `http` -> `https` upgrade on default ports) on Android video requests and remote `poster` requests on both platforms. On iOS video playback, `Cookie` is scoped to the `src` host via `AVURLAssetHTTPCookiesKey`, while other headers (including `Authorization`) use `AVURLAssetHTTPHeaderFieldsKey` and may be forwarded by `AVPlayer` to other hosts, either through a redirect or a multi-host HLS playlist (prefer cookies or signed URLs for cross-host streams on iOS). Non-sensitive headers (`Referer`, `Origin`, `User-Agent`, `X-Custom-*`) are sent to all hosts; avoid secrets in custom header names on multi-host streams. The web target (`<video>`) ignores `headers`.
- One shared player — `play()` replaces the current source
- Local paths must be readable by the app (`storage_path()` or bundled assets)
