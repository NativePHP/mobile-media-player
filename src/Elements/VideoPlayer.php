<?php

namespace NativePHP\MediaPlayer\Elements;

use Native\Mobile\Edge\CallbackRegistry;
use Native\Mobile\Edge\Element;
use NativePHP\MediaPlayer\MediaPlayer;

/**
 * VideoPlayer — inline video surface. Renders as a SwiftUI `VideoPlayer`
 * (AVKit) on iOS and a Media3 `PlayerView` inside a Compose `AndroidView` on Android.
 *
 * With `controls=false` a bare video surface is rendered (no transport
 * chrome) so developers can overlay their own Element UI and drive playback
 * through the `MediaPlayer` facade. Sizing follows the element's layout
 * props (width / height / aspect) like `Image` does.
 */
class VideoPlayer extends Element
{
    protected string $type = 'video_player';

    /** @var array<string, mixed> */
    protected array $videoProps = [];

    public static function make(string $src = ''): static
    {
        $el = new static;
        if ($src !== '') {
            $el->videoProps['src'] = $src;
        }

        return $el;
    }

    public function applyAttributes(array $attrs): void
    {
        if (isset($attrs['src'])) {
            $this->src($attrs['src']);
        }
        if (isset($attrs['controls'])) {
            $this->controls(filter_var($attrs['controls'], FILTER_VALIDATE_BOOLEAN));
        }
        if (isset($attrs['autoplay'])) {
            $this->autoplay(filter_var($attrs['autoplay'], FILTER_VALIDATE_BOOLEAN));
        }
        if (isset($attrs['loop'])) {
            $this->loop(filter_var($attrs['loop'], FILTER_VALIDATE_BOOLEAN));
        }
        if (isset($attrs['muted'])) {
            $this->muted(filter_var($attrs['muted'], FILTER_VALIDATE_BOOLEAN));
        }
        if (isset($attrs['pip'])) {
            $this->pip(filter_var($attrs['pip'], FILTER_VALIDATE_BOOLEAN));
        }
        // Same contract as Image: 1 contain (default), 2 cover, 3 fill.
        // `object-cover` / `object-contain` / `object-fill` classes land
        // here too — the collector folds Tailwind-derived attrs in.
        if (isset($attrs['fit'])) {
            $this->fit((int) $attrs['fit']);
        }
        if (isset($attrs['poster'])) {
            $this->poster($attrs['poster']);
        }
        if (isset($attrs['rate'])) {
            $this->rate((float) $attrs['rate']);
        }
        if (isset($attrs['headers'])) {
            $headers = $attrs['headers'];
            if (is_string($headers)) {
                $decoded = json_decode($headers, true);
                $headers = is_array($decoded) ? $decoded : [];
            }
            if (is_array($headers)) {
                $this->headers($headers);
            }
        }
    }

    public function src(string $src): static
    {
        $this->videoProps['src'] = $src;

        return $this;
    }

    public function controls(bool $value = true): static
    {
        $this->videoProps['controls'] = $value;

        return $this;
    }

    public function autoplay(bool $value = true): static
    {
        $this->videoProps['autoplay'] = $value;

        return $this;
    }

    public function loop(bool $value = true): static
    {
        $this->videoProps['loop'] = $value;

        return $this;
    }

    public function muted(bool $value = true): static
    {
        $this->videoProps['muted'] = $value;

        return $this;
    }

    /**
     * Enable Picture-in-Picture on iOS (inline Compose surfaces on Android
     * share MainActivity, so Android PiP is scoped to MediaPlayer::present()).
     */
    public function pip(bool $pip = true): static
    {
        $this->videoProps['pip'] = $pip;

        return $this;
    }

    /**
     * How the frame is fitted into the surface: 1 contain (letterbox,
     * default), 2 cover (fill and crop — the feed look), 3 fill
     * (stretch). Mirrors Image::fit() and the `object-*` classes.
     */
    public function fit(int $mode): static
    {
        $this->videoProps['fit'] = $mode;

        return $this;
    }

    /**
     * Image shown in place of the video until the player has a frame to
     * draw — a feed page then never pops from black. URL or file path,
     * fitted like the video.
     */
    public function poster(string $src): static
    {
        $this->videoProps['poster'] = $src;

        return $this;
    }

    /**
     * Playback speed clamped to 0.25..4.0.
     */
    public function rate(float $rate): static
    {
        $this->videoProps['rate'] = max(0.25, min(4.0, $rate));

        return $this;
    }

    /**
     * Custom HTTP headers serialized as JSON string for EDGE scalar wire props.
     *
     * @param  array<string, scalar|\Stringable>  $headers
     */
    public function headers(array $headers): static
    {
        $clean = MediaPlayer::sanitizeHeaders($headers);
        $encoded = $clean === [] ? false : json_encode($clean, JSON_UNESCAPED_SLASHES);

        if ($encoded === false) {
            unset($this->videoProps['headers']);
        } else {
            $this->videoProps['headers'] = $encoded;
        }

        return $this;
    }

    protected function defaults(): array
    {
        return [
            'controls' => true,
            'autoplay' => false,
            'loop' => false,
            'muted' => false,
        ];
    }

    protected function resolveProps(CallbackRegistry $registry): array
    {
        return $this->videoProps;
    }
}
