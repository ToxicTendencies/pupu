package app.pupu.watch.core.playback

/**
 * Single in-app web player page shared by the desktop (JCEF) and Android (WebView) engines.
 *
 * The page hosts one uniform JS API — window.PupuPlayer — which drives provider embeds behind a
 * single interface, so the application UI always sees the same player controls regardless of the
 * video source:
 *
 *  - load(spec)  — spec: {provider:"youtube|rutube|vk|hls", id, ownerId, src, proxy, autoplay,
 *    positionSec, rate}
 *  - commands(playing, positionSec, rate) — reconcile with the room playback state
 *  - seek(positionSec) — local seek from the user's slider
 *  - volume(value01, muted) — viewer-local sound (§38 «громкость источника регулируется зрителем
 *    отдельно»); pushed into the active adapter and re-applied on every new video boot
 *  - captions(on) — YouTube service captions; toggled by reloading the current video in place
 *    so the load-time player parameter takes effect
 *  - clear() — drop the current video
 *
 * State is pushed back to the host every 500ms as JSON:
 *  {hasVideo, paused, pos, dur, rate, error, loading}
 *
 * Adapters:
 *  - YouTube: official IFrame Player API, chromeless (controls: 0 / modestbranding / disablekb):
 *    the app's own transport bar is the single control surface for every provider, so all
 *    services look and behave the same (RuTube/VK embeds cannot drop their chrome — their
 *    official APIs expose no such option — but the page around them is identical).
 *  - RuTube: official RutubePlayerJSAPI postMessage protocol (https://github.com/rutube/RutubePlayerJSAPI).
 *  - VK: official VK.VideoPlayer JS API; embed iframe must carry js_api=1 (enforced by videoplayer.js).
 *  - HLS: direct stream resolved by the host (StreamResolver) and played in a <video> element.
 *    With a proxy the page first asks the engine itself whether MSE decodes H.264/AAC: yes
 *    (Android WebView, codec-complete Chromium) → hls.js on the original stream; no (the bundled
 *    CEF is built without proprietary_codecs) → the proxy transcodes to WebM/VP8 on the fly and
 *    the page pumps that byte stream into MSE, mapping element time onto the room position.
 *    Without a proxy the native HLS pipeline is used. Fatal errors are bounded and a watchdog
 *    replaces the old infinite "Загрузка видео…" state with a concrete message.
 */
object PupuPlayerPage {

    /** Base URL used when loading the page (never navigates away from it). */
    const val BASE_URL = "https://app.pupu.local/"

    val HTML: String = """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<style>
html, body { margin: 0; padding: 0; background: #000; overflow: hidden; height: 100%; }
#host { position: absolute; left: 0; top: 0; right: 0; bottom: 0; }
#host iframe, #host > div { width: 100%; height: 100%; border: 0; display: block; background: #000; }
#host video { position: absolute; left: 0; top: 0; width: 100%; height: 100%;
       object-fit: contain; background: #000; }
#msg { position: absolute; left: 0; right: 0; bottom: 0; background: rgba(0,0,0,0.85); color: #e8e8ee;
       font: 14px/1.45 sans-serif; padding: 8px 12px; display: none; }
</style>
</head>
<body>
<div id="host"></div>
<div id="msg"></div>
<script>
(function () {
  'use strict';

  // q/levels — viewer-local quality selector: q = -1 (auto) or the chosen level index,
  // levels = [{"i":…,"h":…,"bw":…}] from hls.js (engine levels) or the transcode variant list.
  var S = { ready: false, playing: false, pos: 0, dur: 0, rate: 1, error: null, loading: false, provider: null, q: -1, levels: [] };
  var adapter = null;
  var pending = null;

  // Viewer-local sound settings (§38 «громкость каждого источника регулируется зрителем отдельно»).
  // They are pushed into the active adapter and re-applied whenever a new video boots.
  var localVolume = 1.0;
  var localMuted = false;
  // YouTube service captions are a load-time player parameter; toggling reloads the current
  // video at its position so the change takes effect without leaving the room.
  var ytCaptions = false;

  var yt = null;
  var ytBootWaiters = [];
  var ytApiFailed = false;
  var rtIframe = null, rtReady = false, rtPlaying = false, rtPos = 0, rtDur = 0;
  // Evidence that the RuTube iframe is actually advancing: changeState events can be lost, and
  // a stale rtPlaying=false used to swallow the room's pause.
  var rtPosAdvancedAt = 0;
  var vkIframe = null, vkApi = null, vkReady = false, vkNoApiAt = 0;
  var hlsVideo = null, hlsEngine = null, hlsReady = false;
  // Direct-HLS state: hlsPosBase maps element time 0 onto the room position (non-zero only when
  // the proxy transcodes — a restarted ffmpeg always starts its WebM timeline at zero).
  var hlsPosBase = 0, hlsSeeded = false, hlsTranscode = false;
  var hlsProxyState = null, hlsWantPlay = false, hlsWantRate = 1, hlsWatchdog = null;
  // Viewer-local transcode quality: -1 = best (highest bitrate), otherwise the master variant
  // index sent to the relay as &q= (hls.js paths use engine.currentLevel instead).
  var hlsQuality = -1;
  var tcGen = 0, tcAbort = null;
  // After a user-driven local seek, room-state reconciliation must not snap the position back
  // for a short window: an authoritative state that was already in flight carries the pre-seek
  // position and used to rewind the video right after the user picked a new time.
  var localSeekQuietUntil = 0;
  // Self-heal state for «звук есть, а видео не двигается»: when playback runs but no frame has
  // reached the compositor for seconds, the page re-issues the currentTime write itself
  // (see frameWatch) — bounded so a truly broken stream can never stutter forever.
  var lastFrameSignalAt = 0, lastDecodedFrames = 0, frameStallSince = 0, frameRecoveryCount = 0;

  var lastReportedStatus = undefined;

  function send(kind, payload) {
    var j = JSON.stringify(payload);
    var prefix = kind === 'S' ? 'S:' : (kind === 'P' ? 'P:' : 'E:');
    if (window.AndroidBridge) {
      try {
        if (kind === 'P' && AndroidBridge.onP2pJson) AndroidBridge.onP2pJson(j);
        else if (kind === 'S' && AndroidBridge.onStateJson) AndroidBridge.onStateJson(j);
        else if (kind !== 'P' && AndroidBridge.onEvent) AndroidBridge.onEvent(j);
      } catch (e) {}
    }
    if (window.cefQuery) { try { cefQuery({ request: prefix + j, persistent: false, onSuccess: function () {}, onFailure: function () {} }); } catch (e) {} }
  }

  function report() {
    send('S', { hasVideo: S.ready, paused: !S.playing, pos: S.pos, dur: S.dur, rate: S.rate, error: S.error, loading: S.loading, q: S.q, levels: S.levels });
  }

  function reportStatus() {
    var key = String(S.error) + '|' + String(S.loading) + '|' + String(S.provider);
    if (key !== lastReportedStatus) {
      lastReportedStatus = key;
      send('E', { error: S.error, loading: S.loading, provider: S.provider });
    }
  }

  function show(text) {
    var m = document.getElementById('msg');
    if (!text) { m.style.display = 'none'; m.textContent = ''; }
    else { m.style.display = 'block'; m.textContent = text; }
  }

  function ensureScript(src, cb) {
    var s = document.createElement('script');
    s.async = true;
    s.onload = function () { cb(true); };
    s.onerror = function () { cb(false); };
    document.head.appendChild(s);
    s.src = src;
  }

  function reset() {
    adapter = null;
    yt = null;
    rtIframe = null; rtReady = false; rtPlaying = false; rtPos = 0; rtDur = 0; rtPosAdvancedAt = 0;
    vkIframe = null; vkApi = null; vkReady = false; vkNoApiAt = 0;
    if (hlsEngine) { try { hlsEngine.destroy(); } catch (e) {} }
    tcGen++;
    if (tcAbort) { try { tcAbort.abort(); } catch (e) {} }
    tcAbort = null;
    hlsEngine = null; hlsVideo = null; hlsReady = false;
    hlsPosBase = 0; hlsSeeded = false; hlsTranscode = false;
    hlsProxyState = null; hlsWantPlay = false; hlsWantRate = 1;
    hlsQuality = -1;
    clearWatchdog();
    localSeekQuietUntil = 0;
    S = { ready: false, playing: false, pos: 0, dur: 0, rate: S.rate, error: null, loading: true, provider: S.provider, q: -1, levels: [] };
    pending = null;
    lastReportedStatus = undefined;
    document.getElementById('host').innerHTML = '';
    show('');
  }

  function clampPos(sec) {
    if (S.dur > 0) return Math.max(0, Math.min(sec, S.dur - 0.3));
    return Math.max(0, sec);
  }

  /* ---------------- viewer-local sound ---------------- */

  function applyVolume() {
    var v = Math.max(0, Math.min(1, localVolume));
    if (adapter === 'hls' && hlsVideo) {
      try {
        hlsVideo.volume = v;
        hlsVideo.muted = localMuted;
      } catch (e) {}
      return;
    }
    if (adapter === 'youtube' && yt && yt.setVolume) {
      try {
        yt.setVolume(Math.round(v * 100));
        if (localMuted) { if (yt.mute) yt.mute(); } else { if (yt.unMute) yt.unMute(); }
      } catch (e) {}
      return;
    }
    if (adapter === 'rutube') {
      rtSend('player:setVolume', { volume: v });
      rtSend(localMuted ? 'player:mute' : 'player:unMute');
      return;
    }
    if (adapter === 'vk' && vkApi) {
      try {
        if (typeof vkApi.setVolume === 'function') vkApi.setVolume(v);
        if (localMuted) { if (typeof vkApi.mute === 'function') vkApi.mute(); }
        else { if (typeof vkApi.unMute === 'function') vkApi.unMute(); }
      } catch (e) {}
    }
  }

  function setVolume(value, muted) {
    if (typeof value === 'number' && !isNaN(value)) localVolume = Math.max(0, Math.min(1, value));
    if (typeof muted === 'boolean') localMuted = muted;
    applyVolume();
  }

  /** YouTube only: service captions are toggled by reloading the current video in place. */
  function setCaptions(on) {
    ytCaptions = !!on;
    if (adapter !== 'youtube' || !yt || !yt.loadVideoById) return;
    try {
      var data = yt.getVideoData ? yt.getVideoData() : null;
      var videoId = data && data.video_id ? data.video_id : null;
      if (!videoId) return;
      var pos = yt.getCurrentTime ? yt.getCurrentTime() : 0;
      var wasPlaying = yt.getPlayerState ? (yt.getPlayerState() === 1 || yt.getPlayerState() === 3) : true;
      S.loading = true;
      reportStatus();
      yt.loadVideoById({ videoId: videoId, startSeconds: Math.floor(pos || 0) });
      if (!wasPlaying) setTimeout(function () { try { yt.pauseVideo(); } catch (e) {} }, 400);
    } catch (e) {}
  }

  /* ---------------- load ---------------- */

  function load(spec) {
    var posSec = Number(spec.positionSec) || 0;
    var autoplay = !!spec.autoplay;
    // Fast path: switching between YouTube videos reuses the live player (loadVideoById is
    // much faster than tearing the iframe down and booting a new YT.Player).
    if (spec.provider === 'youtube' && adapter === 'youtube' && yt && typeof yt.loadVideoById === 'function') {
      S.provider = 'youtube';
      S.loading = true;
      S.error = null;
      pending = { playing: autoplay, posSec: posSec, rate: Number(spec.rate) || 1 };
      reportStatus();
      try {
        yt.loadVideoById({ videoId: String(spec.id || ''), startSeconds: Math.floor(posSec) });
        if (autoplay) { try { yt.playVideo(); } catch (e) {} }
        applyPending();
      } catch (e) {
        reset();
        S.provider = 'youtube';
        pending = { playing: autoplay, posSec: posSec, rate: Number(spec.rate) || 1 };
        loadYouTube(String(spec.id || ''), autoplay, posSec);
      }
      return;
    }
    reset();
    S.provider = spec.provider;
    pending = { playing: autoplay, posSec: posSec, rate: Number(spec.rate) || 1 };
    reportStatus();
    if (spec.provider === 'youtube') {
      adapter = 'youtube';
      loadYouTube(String(spec.id || ''), autoplay, posSec);
    } else if (spec.provider === 'rutube') {
      adapter = 'rutube';
      loadRuTube(String(spec.id || ''), autoplay, posSec);
    } else if (spec.provider === 'vk') {
      adapter = 'vk';
      loadVk(String(spec.ownerId || ''), String(spec.id || ''), autoplay, posSec);
    } else if (spec.provider === 'hls') {
      adapter = 'hls';
      loadHls(String(spec.src || ''), spec.proxy ? String(spec.proxy) : null, autoplay, posSec,
              Number(spec.rate) || 1);
    } else {
      S.loading = false;
      S.error = 'Неизвестный источник видео';
      reportStatus();
    }
  }

  function clear() { reset(); report(); reportStatus(); show(''); }

  function applyPending() {
    if (!pending) return;
    var p = pending;
    pending = null;
    commands(p.playing, p.posSec, p.rate);
  }

  /* ---------------- YouTube ---------------- */

  function whenYtReady(cb) {
    if (window.YT && window.YT.Player) { cb(); return; }
    ytBootWaiters.push(cb);
  }
  window.onYouTubeIframeAPIReady = function () {
    var ws = ytBootWaiters; ytBootWaiters = [];
    for (var i = 0; i < ws.length; i++) { try { ws[i](); } catch (e) {} }
  };
  // Preload the IFrame API as soon as the page opens so the first YouTube video does not
  // wait for the script download on top of the video itself.
  ensureScript('https://www.youtube.com/iframe_api', function (ok) {
    if (!ok) ytApiFailed = true;
  });

  /** Human-readable text for YouTube onError codes (official IFrame Player API error list). */
  function ytErrorMessage(code) {
    switch (code) {
      case 2: return 'YouTube: неверные параметры видео';
      case 5: return 'YouTube: HTML5-плеер не смог воспроизвести видео';
      case 100: return 'YouTube: видео не найдено или удалено';
      case 101:
      case 150: return 'YouTube: владелец запретил встраивание — видео нельзя играть внутри приложения';
      default: return 'YouTube: видео недоступно' + (code ? ' (код ' + code + ')' : '');
    }
  }

  /** Human-readable text for VK VideoPlayer error codes. */
  function vkErrorMessage(code) {
    switch (code) {
      case 1: return 'VK: видео приватное — доступ запрещён';
      case 2:
      case 4:
      case 10:
      case 101: return 'VK: видео удалено или не найдено';
      case 11: return 'VK: видео для взрослых (18+) — требуется вход в VK';
      case 100: return 'VK: неверные параметры видео';
      case 102:
      case 150: return 'VK: доступ к видео запрещён его владельцем';
      case 151:
      case 302: return 'VK: видео заблокировано в вашем регионе или сети';
      case 29:
      case 900: return 'VK: слишком много запросов — подождите и повторите';
      default: return 'VK: видео недоступно в приложении' + (code ? ' (код ' + code + ')' : '') +
        ' — откройте ссылку в браузере: если там играет, значит встраивание запрещено, видео приватное/удалённое или заблокировано по региону';
    }
  }

  /**
   * RuTube's embed messages are vague ("Данное видео недоступно…", "временно недоступно…") and
   * cover several unrelated causes. Match the known wordings so the viewer gets a concrete hint.
   */
  function rutubeErrorMessage(text, code) {
    var raw = String(text || '').trim();
    var lower = raw.toLowerCase();
    var hint;
    if (lower.indexOf('временно недоступно') >= 0) {
      hint = 'обычно это блокировка RuTube в вашей сети/регионе, снятие ролика с публикации или запрет встраивания — откройте ссылку в браузере, чтобы проверить';
    } else if (lower.indexOf('удалено') >= 0 || lower.indexOf('не найдено') >= 0) {
      hint = 'ролик удалён или ссылка устарела';
    } else if (lower.indexOf('приват') >= 0 || lower.indexOf('закрыт') >= 0) {
      hint = 'ролик приватный — доступ только по прямой ссылке из аккаунта владельца';
    } else if (lower.indexOf('заблокировано') >= 0 || lower.indexOf('регион') >= 0) {
      hint = 'ролик заблокирован в вашем регионе или сети';
    } else if (lower.indexOf('встраивание') >= 0 || lower.indexOf('embed') >= 0) {
      hint = 'владелец запретил встраивание — видео нельзя играть внутри приложения';
    } else {
      hint = 'встраивание может быть запрещено, ролик удалён/приватный или заблокирован в вашем регионе/сети';
    }
    var head = raw ? ('RuTube: ' + raw) : ('RuTube: видео недоступно' + (code ? ' (код ' + code + ')' : ''));
    return head + ' — ' + hint;
  }

  function loadYouTube(id, autoplay, posSec) {
    var host = document.getElementById('host');
    var d = document.createElement('div');
    d.id = 'ytp';
    host.appendChild(d);
    var booted = false;
    function boot() {
      if (booted) return;
      if (!window.YT || !window.YT.Player) { setTimeout(boot, 100); return; }
      booted = true;
      yt = new YT.Player('ytp', {
        videoId: id,
        // controls:0 — chromeless embed: playback is driven only by the app transport
        // (the same bar as for RuTube/VK/HLS), so every provider looks the same.
        playerVars: { autoplay: autoplay ? 1 : 0, playsinline: 1, rel: 0, start: Math.floor(posSec), cc_load_policy: ytCaptions ? 1 : 0, controls: 0, modestbranding: 1, disablekb: 1, iv_load_policy: 3 },
        events: {
          onReady: function () {
            S.loading = false;
            S.ready = true;
            S.error = null;
            applyVolume();
            if (autoplay) { try { yt.playVideo(); } catch (e) {} }
            applyPending();
            reportStatus();
          },
          onStateChange: function (e) {
            // Playing/buffering means the video is really up — clear the loading flag.
            if (e && (e.data === 1 || e.data === 3)) {
              if (S.loading) { S.loading = false; S.ready = true; S.error = null; reportStatus(); }
            }
          },
          onError: function (e) {
            S.loading = false;
            S.ready = false;
            S.error = ytErrorMessage(e && e.data);
            reportStatus();
          }
        }
      });
    }
    if (ytApiFailed) { S.loading = false; S.error = 'YouTube: не удалось загрузить плеер'; reportStatus(); return; }
    whenYtReady(boot);
  }

  /* ---------------- RuTube (official RutubePlayerJSAPI) ---------------- */

  function loadRuTube(id, autoplay, posSec) {
    var f = document.createElement('iframe');
    f.allow = 'autoplay; fullscreen; picture-in-picture; encrypted-media';
    var src = 'https://rutube.ru/play/embed/' + encodeURIComponent(id) + '?autoplay=' + (autoplay ? 1 : 0);
    if (posSec > 0) src += '&bmstart=' + Math.floor(posSec);
    f.src = src;
    document.getElementById('host').appendChild(f);
    rtIframe = f;
  }

  function rtSend(type, data) {
    if (!rtIframe || !rtIframe.contentWindow) return;
    try { rtIframe.contentWindow.postMessage(JSON.stringify({ type: type, data: data || {} }), '*'); } catch (e) {}
  }

  function onRuTubeMessage(source, data) {
    if (!rtIframe || source !== rtIframe.contentWindow) return false;
    var d = data;
    if (typeof d === 'string') { try { d = JSON.parse(d); } catch (e) { return true; } }
    if (!d || typeof d !== 'object' || typeof d.type !== 'string') return true;
    if (d.type.indexOf('player:') !== 0 && d.type.indexOf('frame:') !== 0) return true;
    var data_ = d.data || {};
    switch (d.type) {
      case 'player:ready':
        rtReady = true;
        S.loading = false;
        S.ready = true;
        S.error = null;
        applyVolume();
        applyPending();
        reportStatus();
        break;
      case 'player:changeState':
        rtPlaying = data_.state === 'playing';
        break;
      case 'player:currentTime':
        var rtTime = Number(data_.time) || 0;
        if (Math.abs(rtTime - rtPos) > 0.05) rtPosAdvancedAt = Date.now();
        rtPos = rtTime;
        break;
      case 'player:durationChange':
        rtDur = Number(data_.duration) || 0;
        break;
      case 'player:error':
        S.loading = false;
        S.ready = false;
        S.error = rutubeErrorMessage(data_ && data_.text, data_ && data_.code);
        reportStatus();
        break;
      case 'player:playComplete':
        rtPlaying = false;
        break;
      default:
        break;
    }
    return true;
  }

  /* ---------------- VK (official VK.VideoPlayer API, js_api=1 embed) ---------------- */

  function loadVk(oid, id, autoplay, posSec) {
    var f = document.createElement('iframe');
    f.allow = 'autoplay; fullscreen; picture-in-picture; encrypted-media';
    f.src = 'https://vk.com/video_ext.php?oid=' + encodeURIComponent(oid) + '&id=' + encodeURIComponent(id) +
            '&autoplay=' + (autoplay ? 1 : 0) + '&js_api=1';
    document.getElementById('host').appendChild(f);
    vkIframe = f;
    ensureScript('https://vk.com/js/api/videoplayer.js', function (ok) {
      if (!ok || !vkIframe || vkIframe !== f) { vkNoApiAt = Date.now(); return; }
      setTimeout(function () {
        if (!vkIframe || vkIframe !== f) return;
        try {
          if (!window.VK || !window.VK.VideoPlayer) { vkNoApiAt = Date.now(); return; }
          vkApi = VK.VideoPlayer(f);
          vkApi.on('inited', function () {
            vkReady = true;
            S.loading = false;
            S.ready = true;
            S.error = null;
            applyVolume();
            applyPending();
            reportStatus();
          });
          vkApi.on('started', function (d) {
            S.ready = true;
            S.loading = false;
            S.playing = true;
            if (d && typeof d.time === 'number') S.pos = d.time;
            reportStatus();
          });
          vkApi.on('resumed', function () { S.playing = true; });
          vkApi.on('paused', function () { S.playing = false; });
          vkApi.on('seeked', function (d) { if (d && typeof d.time === 'number') S.pos = d.time; });
          vkApi.on('ended', function () { S.playing = false; });
          vkApi.on('timeupdate', function (d) {
            if (!d) return;
            if (typeof d.time === 'number') S.pos = d.time;
            if (typeof d.duration === 'number' && d.duration > 0) S.dur = d.duration;
            if (typeof d.state === 'string') S.playing = d.state === 'playing';
            S.ready = true;
            S.loading = false;
          });
          vkApi.on('error', function (d) {
            S.ready = false;
            S.loading = false;
            S.error = vkErrorMessage(d && d.errorCode);
            reportStatus();
          });
        } catch (e) {
          vkApi = null;
          vkNoApiAt = Date.now();
        }
      }, 300);
    });
    // Without the API we cannot control the embed; keep the state locally extrapolated so the UI
    // still moves, and mark the player usable after a grace period.
    setTimeout(function () {
      if (adapter !== 'vk' || vkIframe !== f) return;
      if (!vkReady && !vkApi) {
        vkNoApiAt = Date.now();
        S.loading = false;
        S.ready = true;
        reportStatus();
      }
    }, 12000);
  }

  /* ---------------- HLS (direct stream resolved by the host) ---------------- */

  function hlsError(text) {
    clearWatchdog();
    S.loading = false;
    S.ready = false;
    S.error = text;
    reportStatus();
  }

  function clearWatchdog() {
    if (hlsWatchdog) { clearTimeout(hlsWatchdog); hlsWatchdog = null; }
  }

  /** The page must never hang on "Загрузка видео…": give the stream a fixed budget to appear. */
  function armWatchdog(ms) {
    clearWatchdog();
    hlsWatchdog = setTimeout(function () {
      hlsWatchdog = null;
      if (adapter === 'hls' && !hlsReady && !S.error) {
        hlsError('Видео не запустилось: поток недоступен, браузер не смог его декодировать ' +
          'или сеть слишком медленная');
      }
    }, ms);
  }

  function canMse(type) {
    try {
      return !!(window.MediaSource && MediaSource.isTypeSupported && MediaSource.isTypeSupported(type));
    } catch (e) { return false; }
  }

  /** True only when MSE really decodes H.264/AAC (measured false in the bundled CEF build). */
  function supportsH264() {
    return canMse('video/mp4; codecs="avc1.4d401e,mp4a.40.2"') ||
           canMse('video/mp4; codecs="avc1.42E01E,mp4a.40.2"');
  }

  function canPlayNativeHls() {
    try {
      var q = document.createElement('video').canPlayType('application/vnd.apple.mpegurl');
      return q === 'probably' || q === 'maybe';
    } catch (e) { return false; }
  }

  function isHlsUrl(url) { return /\.m3u8([?#]|$)/i.test(String(url || '')); }

  function loadHls(src, proxy, autoplay, posSec, rate) {
    if (!src) {
      hlsError('Источник не отдал ссылку на поток — попробуйте открыть видео в браузере');
      return;
    }
    var v = document.createElement('video');
    v.id = 'hp';
    v.playsInline = true;
    v.setAttribute('playsinline', 'playsinline');
    v.preload = 'auto';
    v.autoplay = !!autoplay;
    document.getElementById('host').appendChild(v);
    hlsVideo = v;
    hlsPosBase = 0;
    hlsSeeded = false;
    hlsTranscode = false;
    lastFrameSignalAt = 0;
    lastDecodedFrames = 0;
    frameStallSince = 0;
    frameRecoveryCount = 0;
    hlsProxyState = proxy ? { proxy: proxy, src: src } : null;
    hlsWantPlay = !!autoplay;
    hlsWantRate = rate || 1;
    applyVolume();
    if (rate && rate > 0) { try { v.playbackRate = rate; } catch (e) {} }
    // requestVideoFrameCallback fires only when a frame actually reaches the compositor —
    // the authoritative "the picture is moving" signal for frameWatch.
    if (typeof v.requestVideoFrameCallback === 'function') {
      (function probeFrame() {
        v.requestVideoFrameCallback(function () {
          lastFrameSignalAt = Date.now();
          if (hlsVideo === v) probeFrame();
        });
      })();
    }

    function markReady() {
      hlsReady = true;
      S.ready = true;
      S.loading = false;
      S.error = null;
      clearWatchdog();
      if (!hlsSeeded) {
        hlsSeeded = true;
        // Room position minus the transcode base: 0 when the stream itself starts at the room time.
        var want = (posSec || 0) - hlsPosBase;
        if (!isFinite(want) || want < 0) want = 0;
        // Always write currentTime once metadata exists: the explicit assignment is what makes
        // Chromium schedule the first video frame. The old `want > 0.5` condition skipped it
        // for every stream starting at 0 (the common case) — audio then played over a picture
        // nobody asked to render, and dragging the slider "fixed" it only because a drag
        // assigns currentTime anyway.
        try { v.currentTime = want; } catch (e) {}
      }
      applyVolume();
      if (hlsWantRate > 0) { try { v.playbackRate = hlsWantRate; } catch (e) {} }
      if (hlsWantPlay) { var pr = v.play(); if (pr && pr.catch) pr.catch(function () {}); }
      applyPending();
      reportStatus();
    }

    v.addEventListener('loadedmetadata', markReady);
    v.addEventListener('canplay', function () {
      if (S.loading) { S.loading = false; S.ready = true; S.error = null; reportStatus(); }
    });
    v.addEventListener('play', function () { S.playing = true; S.ready = true; S.loading = false; });
    v.addEventListener('playing', function () {
      S.playing = true; S.ready = true; S.loading = false; S.error = null; reportStatus();
    });
    v.addEventListener('pause', function () { S.playing = false; });
    v.addEventListener('waiting', function () { S.loading = true; });
    v.addEventListener('ended', function () { S.playing = false; });
    v.addEventListener('error', function () {
      var code = v.error ? v.error.code : 0;
      if (window.__parts && window.__parts.length) {
        try { window.__blobUrl = URL.createObjectURL(new Blob(window.__parts, { type: 'video/webm' })); } catch (e) {}
      }
      hlsError('Не удалось воспроизвести поток' + (code ? ' (код ' + code + ')' : '') +
        ' — источник недоступен в вашей сети либо поток отклонён провайдером');
    });

    armWatchdog(25000);

    if (proxy) {
      if (supportsH264()) {
        // Android WebView and codec-complete Chromium: hls.js on the original stream, no re-encode.
        bootHlsJs(proxy + encodeURIComponent(src), v, autoplay);
      } else if (!window.MediaSource && canPlayNativeHls()) {
        try {
          v.src = proxy + encodeURIComponent(src);
          if (autoplay) { var pr = v.play(); if (pr && pr.catch) pr.catch(function () {}); }
        } catch (e) {
          hlsError('Не удалось открыть поток: ' + e.message);
        }
      } else {
        // Engine without H.264 (bundled CEF): ask the proxy for a WebM/VP8 stream MSE accepts.
        bootTranscode(autoplay, posSec);
      }
      return;
    }
    if (isHlsUrl(src) && !canPlayNativeHls()) {
      hlsError('Это устройство не умеет HLS-потоки напрямую — приложению нужен локальный прокси для этого видео');
      return;
    }
    try {
      v.src = src;
      if (autoplay) { var pr = v.play(); if (pr && pr.catch) pr.catch(function () {}); }
    } catch (e) {
      hlsError('Не удалось открыть поток: ' + e.message);
    }
  }

  function bootHlsJs(target, v, autoplay) {
    ensureScript(location.origin + '/hls.js', function (ok) {
      var usable = ok && window.Hls && window.Hls.isSupported();
      if (!usable) {
        try { v.src = target; } catch (e) {}
        return;
      }
      try {
        var engine = new window.Hls({ enableWorker: true });
        var netTries = 0, mediaTries = 0;
        hlsEngine = engine;
        engine.on(window.Hls.Events.ERROR, function (event, data) {
          if (!data || !data.fatal || hlsEngine !== engine) return;
          // Bounded recovery: endless startLoad()/recoverMediaError() loops used to leave the
          // player stuck on "Загрузка видео…" forever.
          if (data.type === window.Hls.ErrorTypes.NETWORK_ERROR && netTries < 4) {
            netTries++;
            try { engine.startLoad(); return; } catch (e) {}
          }
          if (data.type === window.Hls.ErrorTypes.MEDIA_ERROR && mediaTries < 3) {
            mediaTries++;
            try { engine.recoverMediaError(); return; } catch (e) {}
          }
          hlsError('Не удалось воспроизвести поток' +
            (data.details ? ' (' + data.details + ')' : '') +
            ' — источник недоступен в вашей сети либо поток отклонён провайдером');
        });
        engine.on(window.Hls.Events.MANIFEST_PARSED, function () {
          if (hlsWantPlay) { var pr = v.play(); if (pr && pr.catch) pr.catch(function () {}); }
        });
        engine.loadSource(target);
        engine.attachMedia(v);
      } catch (e) {
        hlsError('Не удалось запустить поток: ' + e.message);
      }
    });
  }

  /* ---------------- transcoded WebM (engines without H.264) ---------------- */

  function bootTranscode(autoplay, posSec) {
    if (!hlsProxyState) {
      hlsError('Локальный прокси недоступен для этого видео');
      return;
    }
    fetchQualityList();
    startTranscode(posSec > 0 ? posSec : 0, !!autoplay);
  }

  /** Asks the relay for the master playlist's variant list (quality selector UI). */
  function fetchQualityList() {
    var state = hlsProxyState;
    if (!state) return;
    fetch(state.proxy + encodeURIComponent(state.src) + '&levels=1').then(function (res) {
      if (!res.ok) return null;
      return res.json();
    }).then(function (list) {
      if (!hlsProxyState || hlsProxyState.src !== state.src) return;
      S.levels = Array.isArray(list) ? list : [];
      S.q = hlsQuality;
      try { report(); } catch (e) {}
    }).catch(function () {});
  }

  /**
   * Starts (or restarts at [baseSec] after a seek) the proxied transcode: fetch a WebM/VP8 byte
   * stream and feed it into MSE. Every restart bumps tcGen so the previous pump stops reading.
   */
  function startTranscode(baseSec, wantPlay) {
    var state = hlsProxyState;
    if (!state || !hlsVideo) return;
    tcGen++;
    var gen = tcGen;
    if (tcAbort) { try { tcAbort.abort(); } catch (e) {} }
    tcAbort = (typeof AbortController === 'function') ? new AbortController() : null;
    hlsTranscode = true;
    window.__parts = []; window.__cap = 0; window.__app = []; window.__tb = 0; window.__blobUrl = null;
    // A fresh MediaSource gets a fresh self-heal budget (the old counters describe the
    // torn-down stream and would either suppress or misfire the recovery).
    lastFrameSignalAt = Date.now();
    lastDecodedFrames = 0;
    frameStallSince = 0;
    frameRecoveryCount = 0;
    hlsPosBase = baseSec > 0 ? baseSec : 0;
    hlsWantPlay = !!wantPlay;
    S.loading = true;
    S.error = null;
    reportStatus();

    var v = hlsVideo;
    var media = new MediaSource();
    var previous = v.src;
    v.src = URL.createObjectURL(media);
    try { if (previous && previous.indexOf('blob:') === 0) URL.revokeObjectURL(previous); } catch (e) {}
    try { if (hlsWantRate > 0) v.playbackRate = hlsWantRate; } catch (e) {}
    media.addEventListener('sourceopen', function onOpen() {
      media.removeEventListener('sourceopen', onOpen);
      if (gen !== tcGen) return;
      transcodePump(gen, media);
    });
  }

  function transcodePump(gen, media) {
    var state = hlsProxyState;
    if (!state) return;
    var url = state.proxy + encodeURIComponent(state.src) +
      '&fmt=webm&pos=' + Math.max(0, Math.floor(hlsPosBase || 0)) + '&q=' + hlsQuality;
    var init = tcAbort ? { signal: tcAbort.signal } : undefined;
    fetch(url, init).then(function (res) {
      if (gen !== tcGen) return;
      if (!res.ok) {
        return res.text().then(function (t) {
          hlsError('Не удалось получить поток' + (res.status ? ' (код ' + res.status + ')' : '') +
            (t ? ': ' + String(t).replace(/\s+/g, ' ').substring(0, 160).trim() : ''));
        });
      }
      var dur = parseFloat(res.headers.get('x-pupu-duration'));
      if (isFinite(dur) && dur > 0) S.dur = dur;
      var codecs = String(res.headers.get('x-pupu-codecs') || 'vp8,opus').replace(/[^a-z0-9.,]/gi, '');
      var sb;
      try {
        sb = media.addSourceBuffer('video/webm; codecs="' + codecs + '"');
      } catch (e) {
        hlsError('Браузер отказался от формата транскода: ' + (e && e.message ? e.message : e));
        return;
      }
      streamInto(gen, media, sb, res);
    }).catch(function (e) {
      if (gen !== tcGen) return;
      if (e && (e.name === 'AbortError' || e.name === 'NotAllowedError')) return;
      hlsError('Не удалось получить поток: ' + (e && e.message ? e.message : e));
    });
  }

  function streamInto(gen, media, sb, res) {
    var v = hlsVideo;
    var gotBytes = 0;
    var reader = (res.body && res.body.getReader) ? res.body.getReader() : null;

    function alive() { return gen === tcGen && hlsVideo === v; }
    function fail(msg) { if (alive()) hlsError(msg); }
    function waitUpdate() { sb.addEventListener('updateend', step, { once: true }); }

    function ahead() {
      try {
        var b = v.buffered;
        if (!b || b.length === 0) return 0;
        return b.end(b.length - 1) - (v.currentTime || 0);
      } catch (e) { return 0; }
    }

    /** Keeps the append buffer bounded; returns true when a remove() was scheduled. */
    function needTrim() {
      try {
        if (sb.updating) return false;
        var b = v.buffered;
        if (b && b.length && (v.currentTime || 0) - b.start(0) > 90) {
          sb.remove(0, (v.currentTime || 0) - 60);
          return true;
        }
      } catch (e) {}
      return false;
    }

    function finish() {
      if (!alive()) return;
      var end = function () {
        try { if (media.readyState === 'open') media.endOfStream(); } catch (e) {}
      };
      if (sb.updating) sb.addEventListener('updateend', end, { once: true }); else end();
      if (!hlsReady && gotBytes === 0) {
        fail('Транскод не вернул данных — установите ffmpeg либо проверьте ссылку на видео');
        return;
      }
      if (hlsReady && S.dur > 0 && ahead() < 0.5 && S.dur - (hlsPosBase + (v.currentTime || 0)) > 10) {
        fail('Транскод оборвался до конца видео — повторите попытку и проверьте ffmpeg');
      }
    }

    if (!reader) {
      res.arrayBuffer().then(function (buf) {
        if (!alive()) return;
        gotBytes = buf.byteLength;
        try {
          sb.appendBuffer(new Uint8Array(buf));
        } catch (e) {
          fail('Не удалось буферизовать видео: ' + (e && e.message ? e.message : e));
          return;
        }
        sb.addEventListener('updateend', finish, { once: true });
      }).catch(function (e) {
        fail('Не удалось прочитать поток: ' + (e && e.message ? e.message : e));
      });
      return;
    }

    function step() {
      if (!alive()) return;
      if (sb.updating) { waitUpdate(); return; }
      if (needTrim()) { waitUpdate(); return; }
      if (ahead() > 45) { setTimeout(step, 60); return; }  // backpressure onto the proxy/ffmpeg
      reader.read().then(function (r) {
        if (!alive()) return;
        if (r.done) { finish(); return; }
        gotBytes += (r.value && r.value.byteLength) || 0;
        window.__tb = (window.__tb || 0) + ((r.value && r.value.byteLength) || 0);
        if (window.__app && window.__app.length < 60 && r.value) {
          var b = (r.value instanceof Uint8Array) ? r.value : new Uint8Array(r.value), h = '';
          for (var i = 0; i < Math.min(8, b.length); i++) h += (b[i] < 16 ? '0' : '') + b[i].toString(16);
          window.__app.push({ n: window.__app.length, len: b.length, hdr: h });
        }
        if (window.__parts && window.__cap < 2000000 && r.value) {
          window.__parts.push((r.value instanceof Uint8Array) ? r.value.slice(0) : new Uint8Array(r.value.slice(0)));
          window.__cap += r.value.byteLength;
        }
        try {
          sb.appendBuffer(r.value);
        } catch (e) {
          if (e && e.name === 'QuotaExceededError') {
            if (needTrim()) { waitUpdate(); return; }
            fail('Не хватает памяти браузера для буфера видео');
            return;
          }
          fail('Не удалось буферизовать видео: ' + (e && e.message ? e.message : e));
          return;
        }
        waitUpdate();
      }).catch(function (e) {
        if (!alive()) return;
        if (e && e.name === 'AbortError') return;
        fail('Не удалось дочитать поток: ' + (e && e.message ? e.message : e));
      });
    }

    step();
  }

  /** True when the element's buffer already covers [t] (with a safety margin at the end). */
  function bufferedContains(v, t) {
    try {
      var b = v.buffered;
      if (!b) return false;
      for (var i = 0; i < b.length; i++) {
        if (t >= b.start(i) && t <= b.end(i) - 0.5) return true;
      }
    } catch (e) {}
    return false;
  }

  /** Seek for the direct-HLS adapter: inside the transcode timeline it restarts the proxy. */
  function hlsSeekTo(target) {
    if (!hlsVideo) return;
    if (hlsTranscode) {
      var relative = target - hlsPosBase;
      // In-buffer seeks play instantly: restarting the proxy tears the picture down for the
      // whole resolve+spawn+encode round trip, and a drag inside what is already transcoded
      // needs nothing of the sort. Restart only when the target lies outside the buffer.
      if (relative >= 0 && bufferedContains(hlsVideo, relative)) {
        try { hlsVideo.currentTime = relative; } catch (e) {}
        return;
      }
      var current = hlsPosBase + (hlsVideo.currentTime || 0);
      if (Math.abs(current - target) <= 1.5) return;
      startTranscode(target, hlsWantPlay);
      return;
    }
    try { hlsVideo.currentTime = target; } catch (e) {}
  }

  /** Frames that left the decoder for this element (any of the available counters). */
  function videoFramesDecoded(v) {
    try {
      if (v.getVideoPlaybackQuality) {
        var q = v.getVideoPlaybackQuality();
        if (q && q.totalVideoFrames > 0) return q.totalVideoFrames;
      }
    } catch (e) {}
    return v.webkitDecodedFrameCount || 0;
  }

  /**
   * Self-heal for «звук есть, а видео не двигается»: playback runs but nothing has reached the
   * compositor for seconds — re-issue the currentTime write, which makes Chromium resynchronize
   * the decoder and present a frame (this is exactly what dragging the time slider did by hand).
   * Bounded to three attempts per stream start so a genuinely broken stream cannot stutter.
   */
  function frameWatch() {
    if (adapter !== 'hls' || !hlsVideo || !hlsReady || S.error) { frameStallSince = 0; return; }
    var v = hlsVideo;
    var frames = videoFramesDecoded(v);
    if (frames > lastDecodedFrames) {
      lastDecodedFrames = frames;
      lastFrameSignalAt = Date.now();
    }
    if (v.paused || v.ended || (v.currentTime || 0) < 0.05) { frameStallSince = 0; return; }
    if (lastFrameSignalAt > 0 && Date.now() - lastFrameSignalAt < 3000) { frameStallSince = 0; return; }
    var now = Date.now();
    if (!frameStallSince) { frameStallSince = now; return; }
    if (now - frameStallSince < 4000 || frameRecoveryCount >= 3) return;
    frameRecoveryCount++;
    frameStallSince = now;
    try { v.currentTime = Math.max(0, (v.currentTime || 0) - 0.01); } catch (e) {}
  }

  /**
   * Viewer-local quality pick (§ «нет настройки качества»): -1 = auto, otherwise a level index.
   * hls.js paths switch the engine level in place; the transcode path restarts the proxy on the
   * chosen variant, keeping the current room position and play/pause state.
   */
  function setQuality(level) {
    var i = (typeof level === 'number' && isFinite(level)) ? Math.round(level) : -1;
    if (i < -1) i = -1;
    if (hlsEngine) {
      try { hlsEngine.currentLevel = i; } catch (e) {}
      S.q = i;
      return;
    }
    if (!hlsProxyState || !hlsVideo || hlsQuality === i) return;
    hlsQuality = i;
    S.q = i;
    if (hlsTranscode) {
      var position = hlsPosBase + (hlsVideo.currentTime || 0);
      startTranscode(position, !hlsVideo.paused && !hlsVideo.ended);
    }
  }

  /* ---------------- window messages ---------------- */

  window.addEventListener('message', function (e) {
    try {
      if (onRuTubeMessage(e.source, e.data)) return;
    } catch (err) {}
  });

  /* ---------------- commands from the room state ---------------- */

  function commands(playing, posSec, rate, seek) {
    if (!S.ready) {
      pending = { playing: !!playing, posSec: Number(posSec) || 0, rate: Number(rate) || 1 };
      return;
    }
    var target = clampPos(Number(posSec) || 0);
    // Position reconciliation is suppressed briefly after a local user seek: an authoritative
    // state that was already in flight carries the pre-seek position and used to rewind. The
    // caller can also opt out entirely (seek === false) — a speed change must never seek.
    var allowSeek = seek !== false && Date.now() >= localSeekQuietUntil;
    if (adapter === 'youtube' && yt && yt.getPlayerState) {
      try {
        var st = yt.getPlayerState();
        if (playing && st !== 1 && st !== 3) yt.playVideo();
        // Pause in every state except an already-paused player: buffering (st 3) used to
        // swallow the pause, and the video resumed as soon as the buffer recovered.
        if (!playing && st !== 2) yt.pauseVideo();
        if (allowSeek && S.dur > 0 && Math.abs((S.pos || 0) - target) > 1.5) yt.seekTo(target, true);
        if (rate && yt.setPlaybackRate && Math.abs((S.rate || 1) - rate) > 0.01) yt.setPlaybackRate(rate);
      } catch (e) {}
      return;
    }
    if (adapter === 'rutube') {
      if (playing !== rtPlaying) {
        rtSend(playing ? 'player:play' : 'player:pause');
      } else if (!playing && Date.now() - rtPosAdvancedAt < 1500) {
        // changeState can be missed while the iframe keeps advancing — resend the pause when
        // the reported position proves the player is still playing.
        rtSend('player:pause');
      }
      if (allowSeek && rtDur > 0 && Math.abs(rtPos - target) > 1.5) rtSend('player:setCurrentTime', { time: target });
      return;
    }
    if (adapter === 'vk') {
      if (vkApi) {
        try {
          var vst = vkApi.getState ? vkApi.getState() : null;
          if (playing && vst !== 'playing' && vkApi.play) vkApi.play();
          if (!playing && vst === 'playing' && vkApi.pause) vkApi.pause();
          if (allowSeek && S.dur > 0 && Math.abs(S.pos - target) > 1.5 && vkApi.seek) vkApi.seek(target);
        } catch (e) {}
      } else {
        // Control-less fallback: nudge local extrapolation only.
        S.playing = !!playing;
      }
      return;
    }
    if (adapter === 'hls' && hlsVideo) {
      hlsWantPlay = !!playing;
      if (rate && rate > 0) hlsWantRate = rate;
      try {
        if (playing && hlsVideo.paused) { var pr = hlsVideo.play(); if (pr && pr.catch) pr.catch(function () {}); }
        if (!playing && !hlsVideo.paused) hlsVideo.pause();
        if (allowSeek && S.dur > 0 && Math.abs((S.pos || 0) - target) > 1.5) hlsSeekTo(target);
        if (rate && Math.abs((hlsVideo.playbackRate || 1) - rate) > 0.01) hlsVideo.playbackRate = rate;
      } catch (e) {}
      return;
    }
    pending = { playing: !!playing, posSec: Number(posSec) || 0, rate: Number(rate) || 1 };
  }

  function seek(posSec) {
    if (!S.ready) {
      if (pending) pending.posSec = Number(posSec) || 0;
      return;
    }
    var target = clampPos(Number(posSec) || 0);
    S.pos = target;
    // A local seek wins over in-flight room states for a short window (see localSeekQuietUntil).
    localSeekQuietUntil = Date.now() + 1500;
    if (adapter === 'youtube' && yt && yt.seekTo) { try { yt.seekTo(target, true); } catch (e) {} return; }
    if (adapter === 'rutube') { rtSend('player:setCurrentTime', { time: target }); return; }
    if (adapter === 'vk' && vkApi && vkApi.seek) { try { vkApi.seek(target); } catch (e) {} }
    if (adapter === 'hls') hlsSeekTo(target);
  }

  /* ---------------- state collection ---------------- */

  function collect() {
    if (adapter === 'youtube' && yt && yt.getCurrentTime) {
      try {
        var st = yt.getPlayerState();
        S.playing = (st === 1 || st === 3);
        S.pos = yt.getCurrentTime() || 0;
        var d = yt.getDuration() || 0;
        if (d > 0) S.dur = d;
        if (yt.getPlaybackRate) S.rate = yt.getPlaybackRate() || 1;
        S.ready = true;
      } catch (e) {}
      return;
    }
    if (adapter === 'rutube') {
      S.ready = rtReady;
      S.playing = rtPlaying;
      S.pos = rtPos;
      if (rtDur > 0) S.dur = rtDur;
      S.rate = 1;
      return;
    }
    if (adapter === 'vk') {
      if (vkApi) {
        try {
          var vst = vkApi.getState ? vkApi.getState() : null;
          S.playing = (vst === 'playing');
          var t = vkApi.getCurrentTime ? vkApi.getCurrentTime() : null;
          if (typeof t === 'number' && t >= 0) S.pos = t;
          var vd = vkApi.getDuration ? vkApi.getDuration() : null;
          if (typeof vd === 'number' && vd > 0) S.dur = vd;
          S.ready = vkReady;
        } catch (e) {}
      } else if (vkNoApiAt > 0) {
        S.ready = true;
        var now = Date.now() / 1000;
        if (S.playing) S.pos = S.pos + (now - (S.vkLast || now));
        S.vkLast = now;
      }
      return;
    }
    if (adapter === 'hls') {
      if (hlsVideo) {
        try {
          S.playing = !hlsVideo.paused && !hlsVideo.ended;
          if (typeof hlsVideo.currentTime === 'number' && isFinite(hlsVideo.currentTime)) {
            S.pos = hlsPosBase + hlsVideo.currentTime;
          }
          if (isFinite(hlsVideo.duration) && hlsVideo.duration > 0) S.dur = hlsVideo.duration;
          if (hlsVideo.playbackRate > 0) S.rate = hlsVideo.playbackRate;
          S.ready = hlsReady;
        } catch (e) {}
      }
      // Quality selector: with hls.js the levels come from the engine (transcode paths keep the
      // list fetched by fetchQualityList and their q in hlsQuality).
      if (hlsEngine && hlsEngine.levels && hlsEngine.levels.length) {
        try {
          var levels = [];
          for (var levelIndex = 0; levelIndex < hlsEngine.levels.length; levelIndex++) {
            var level = hlsEngine.levels[levelIndex];
            levels.push({ i: levelIndex, h: level.height || 0, bw: level.bitrate || 0 });
          }
          S.levels = levels;
          S.q = hlsEngine.autoLevelEnabled ? -1 : hlsEngine.currentLevel;
        } catch (e) {}
      }
    }
  }

  function tick() {
    try { collect(); } catch (e) {}
    try { frameWatch(); } catch (e) {}
    try { report(); reportStatus(); } catch (e) {}
  }

  // --- Direct channels to other participants (protocol 1.7/1.8) -------------------------
  // The room socket only relays SDP/ICE between the two peers; the bytes travel on
  // DataChannels. This page keeps NAMED channels, and since §123 (multi-peer) each
  // channel holds a MAP of peers instead of one connection — the owner side keeps one
  // connection per remote installationId, so several viewers can watch the same stream
  // («много зрителей» for §121/§122/§123, and the fan-out sound §66 will need):
  //   'media'  — file windows (§121) and web-source frames (§122) of a playback source
  //   'screen' — screen-share frames (§123)
  //   'audio'  — the audio-share stream (§66)
  //   'src:<sourceId>' — ONE DYNAMIC CHANNEL PER MULTI-VIEW STREAM (§124): created on
  //                      demand (a viewer opening it, an owner answering an offer on it)
  //                      and dropped by close — its entry must not outlive the
  //                      subscription. An unknown channel name is REFUSED, never silently
  //                      routed into 'media' (that fallback was a quiet data loss).
  // The peer key is always THE OTHER SIDE's installationId: a viewer keys by the owner it
  // connected to, an owner keys by each viewer that sent an offer. Broadcasts (frame,
  // pageSend) go to every open peer of the channel; point-to-point replies (put) carry the
  // peer they must reach. Every page-to-host message goes out as a 'P:' event tagged with
  // `ch` and — wherever the host needs the sender — `peer`, stamped by the RECEIVING page
  // from the connection the message arrived on (need/open/closed/page_on/off/ack). Room-
  // bound signalling (offer/answer/candidate) carries `ch` over the relay; the relay stamps
  // fromInstallationId, which is exactly the key that picks the peer.
  // mode 'file'  — incoming binary = 4-byte offset + window bytes (§121)
  // mode 'page'  — incoming binary = page frame header + JPEG (§122/§123); channel-level
  // outbox       — per peer: control strings written before the channel opened, flushed on open
  var CH = {
    media: { mode: 'file', peers: {}, pending: [] },
    screen: { mode: 'page', peers: {}, pending: [] },
    audio: { mode: 'page', peers: {}, pending: [] }
  };
  // Resolve a channel name to a LIVE key: an omitted name means 'media' (the classic
  // default), an existing channel its own key, and anything unknown is refused (null) —
  // no more quiet fallback into 'media'.
  function chKey(name) {
    if (name === undefined || name === null || name === '') return 'media';
    return CH[name] ? name : null;
  }
  // Get-or-create: only the two places where a channel legitimately appears from outside —
  // a viewer opening a stream channel (connect) and an owner answering an offer on one
  // (signal). Dynamic `src:` keys start here; the fixed channels already exist.
  function chOpen(name) {
    var key = chKey(name);
    if (key) return key;
    if (typeof name === 'string' && name.length > 4 && name.length <= 260 && name.indexOf('src:') === 0) {
      CH[name] = { mode: 'page', peers: {}, pending: [] };
      return name;
    }
    return null;
  }
  function chState(name) { var key = chKey(name); return key ? CH[key] : null; }
  function peerOf(name, id) {
    var st = chState(name);
    if (!st) return null;
    if (!st.peers[id]) st.peers[id] = { pc: null, dc: null, role: null, fileId: null, outbox: [] };
    return st.peers[id];
  }
  function eachPeer(name, fn) {
    var st = chState(name);
    for (var id in st.peers) fn(id, st.peers[id]);
  }
  // The peer to address when the host gave no id: only unambiguous with exactly one open.
  function solePeer(name) {
    var st = chState(name), found = null, count = 0;
    for (var id in st.peers) {
      var c = st.peers[id];
      if (c.dc && c.dc.readyState === 'open') { found = c; count++; }
    }
    return count === 1 ? found : null;
  }

  function p2pB64(u8) {
    var s = '', step = 0x8000;
    for (var i = 0; i < u8.length; i += step) {
      s += String.fromCharCode.apply(null, u8.subarray(i, i + step));
    }
    return btoa(s);
  }

  function p2pBytes(b64) {
    var bin = atob(b64), u8 = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
    return u8;
  }

  function p2pEmit(type, payload) {
    payload.t = type;
    send('P', payload);
  }

  function p2pPc(name, id) {
    var c = peerOf(name, id);
    if (c.pc) return c.pc;
    var pc = new RTCPeerConnection({ iceServers: [] });
    pc.onicecandidate = function (e) {
      if (!e.candidate) return;
      p2pEmit('candidate', {
        toInstallationId: id,
        ch: name,
        candidate: { candidate: e.candidate.candidate, sdpMid: e.candidate.sdpMid, sdpMLineIndex: e.candidate.sdpMLineIndex }
      });
    };
    c.pc = pc;
    return pc;
  }

  function p2pQueueSend(name, id, text) {
    var c = peerOf(name, id);
    if (!c) return;
    try {
      if (c.dc && c.dc.readyState === 'open') { c.dc.send(text); return; }
      // Keep the newest control messages: page_state/page_ack matter more than old ones.
      if (c.outbox.length >= 32) c.outbox.shift();
      c.outbox.push(text);
    } catch (e) {}
  }

  function p2pFlush(name, id) {
    var c = peerOf(name, id);
    if (!c || !c.dc || c.dc.readyState !== 'open') return;
    var pending = c.outbox;
    c.outbox = [];
    for (var i = 0; i < pending.length; i++) {
      try { c.dc.send(pending[i]); } catch (e) {}
    }
  }

  // `name` is the RESOLVED key of the channel this connection belongs to: late handlers
  // (onopen/onclose after the channel's entry was dropped) still report THAT channel —
  // re-resolving would either miss it or misroute it.
  function p2pBind(dc, name, id) {
    var c = peerOf(name, id);
    if (!c) return;
    c.dc = dc;
    dc.binaryType = 'arraybuffer';
    dc.onopen = function () {
      p2pEmit('open', { fileId: c.fileId, ch: name, peer: id });
      p2pFlush(name, id);
      // Announcements written while NOBODY was attached (page_state before the first
      // viewer) reach this first peer — the old channel-level outbox did that implicitly.
      var st = chState(name);
      if (st) {
        var pending = st.pending;
        st.pending = [];
        for (var i = 0; i < pending.length; i++) {
          try { c.dc.send(pending[i]); } catch (e) {}
        }
      }
    };
    dc.onclose = function () { p2pEmit('closed', { fileId: c.fileId, ch: name, peer: id }); };
    dc.onmessage = function (ev) {
      try {
        if (typeof ev.data === 'string') {
          var m = JSON.parse(ev.data);
          // Owner side: the viewer asks for a window; `peer` routes the host's reply back to
          // THAT viewer — with several viewers each one requests its own windows (§123).
          if (m && m.t === 'want') { p2pEmit('need', { off: m.off, len: m.len, ch: name, peer: id }); return; }
          // Control messages of the frame stream (page_on/off/ack/meta/state) are forwarded
          // to the host with their own type, channel and sender; the page never interprets
          // them — `peer` is stamped HERE, from the connection they arrived on.
          if (m && m.t) { m.ch = name; m.peer = id; p2pEmit(m.t, m); }
          return;
        }
        var u8 = ev.data instanceof ArrayBuffer ? new Uint8Array(ev.data) : null;
        if (!u8) return;
        var st = chState(name);
        if (st && st.mode === 'page') {
          // Frame stream (§122/§123): hand the whole framed message to the host, which owns
          // the format (PageFrameWire) — the page only knows which parser is active.
          if (u8.length < 8) return;
          p2pEmit('page_frame', { b64: p2pB64(u8), ch: name });
          return;
        }
        if (!st || u8.length < 4) return;
        var off = ((u8[0] << 24) | (u8[1] << 16) | (u8[2] << 8) | u8[3]) >>> 0;
        // Viewer side: a framed window from the owner, handed to RemoteMediaSource.
        p2pEmit('deliver', { off: off, b64: p2pB64(u8.subarray(4)), ch: name });
      } catch (e) {}
    };
  }

  window.PupuP2P = {
    supported: function () { return typeof RTCPeerConnection !== 'undefined'; },

    // Viewer: open one named channel towards one owner and put the offer on the wire.
    // A §124 stream channel (`src:<sourceId>`) is created here on demand; an unknown
    // channel name is refused instead of quietly opening 'media'.
    connect: function (toInstallationId, fileId, channel) {
      var name = chOpen(channel);
      if (!name) { p2pEmit('failed', { reason: 'Неизвестный канал: ' + channel, ch: channel }); return false; }
      if (!window.PupuP2P.supported()) { p2pEmit('failed', { reason: 'WebRTC недоступен', ch: name }); return false; }
      try {
        var c = peerOf(name, toInstallationId);
        // A reconnect after a dropped channel must start from a fresh peer: the previous
        // RTCPeerConnection is closed and cannot renegotiate. Only THIS peer's connection
        // is replaced — the other peers of the channel keep working (§123 multi-peer).
        if (c.pc) { try { c.pc.close(); } catch (e) {} c.pc = null; c.dc = null; }
        c.outbox = [];
        c.role = 'viewer';
        c.fileId = fileId;
        var pc = p2pPc(name, toInstallationId);
        pc.ondatachannel = function (e) { p2pBind(e.channel, name, toInstallationId); };
        p2pBind(pc.createDataChannel('pupu', { ordered: true }), name, toInstallationId);
        pc.createOffer().then(function (offer) {
          return pc.setLocalDescription(offer).then(function () {
            p2pEmit('offer', { toInstallationId: toInstallationId, sdp: offer.sdp, fileId: fileId, ch: name });
          });
        }).catch(function (e) { p2pEmit('failed', { reason: String((e && e.message) || e), ch: name }); });
        return true;
      } catch (e) {
        p2pEmit('failed', { reason: String((e && e.message) || e), ch: name });
        return false;
      }
    },

    // Everything relayed by the room arrives here: `payload.ch` names the channel and
    // `payload.fromInstallationId` (stamped by the relay) picks WHICH peer of it. An offer
    // may legitimately name a stream channel this page has never seen (a viewer opening
    // `src:<sourceId>`): create it here; any other message on an unknown channel is
    // refused rather than answered on 'media'.
    signal: function (type, payload) {
      if (!window.PupuP2P.supported()) return;
      try {
        var from = payload && payload.fromInstallationId;
        if (!from) return;
        var name = type === 'offer' ? chOpen(payload && payload.ch) : chKey(payload && payload.ch);
        if (!name) return;
        var c = peerOf(name, from);
        if (!c) return;
        if (type === 'offer') {
          // A fresh offer means the far side rebuilt its peer (reconnect): answer on a
          // fresh connection too — the OTHER peers of this channel stay untouched.
          if (c.pc) { try { c.pc.close(); } catch (e) {} c.pc = null; c.dc = null; }
          c.outbox = [];
          c.role = 'owner';
          c.fileId = payload.fileId || c.fileId;
          var pc = p2pPc(name, from);
          pc.ondatachannel = function (e) { p2pBind(e.channel, name, from); };
          pc.setRemoteDescription({ type: 'offer', sdp: payload.sdp }).then(function () { return pc.createAnswer(); })
            .then(function (ans) {
              return pc.setLocalDescription(ans).then(function () {
                p2pEmit('answer', { toInstallationId: from, sdp: ans.sdp, ch: name });
              });
            })
            .catch(function (e) { p2pEmit('failed', { reason: String((e && e.message) || e), ch: name }); });
        } else if (type === 'answer') {
          if (c.pc) c.pc.setRemoteDescription({ type: 'answer', sdp: payload.sdp }).catch(function () {});
        } else if (type === 'candidate' && payload.candidate && c.pc) {
          c.pc.addIceCandidate(payload.candidate).catch(function () {});
        }
      } catch (e) {}
    },

    // Host -> page (viewer): ask the owner for a window of the media channel's file.
    want: function (off, len) {
      try {
        var st = chState('media');
        for (var id in st.peers) {
          var c = st.peers[id];
          if (c.role === 'viewer' && c.dc && c.dc.readyState === 'open') {
            c.dc.send(JSON.stringify({ t: 'want', off: off, len: len }));
            return;
          }
        }
      } catch (e) {}
    },

    // Host -> page (owner): bytes just read from the local file, framed with their offset.
    // `peer` names the viewer that asked (§123 multi-peer): each viewer requests its own
    // windows and must get ITS answer back — with no id only an unambiguous single peer
    // (the classic one-viewer setup) is addressed.
    put: function (off, b64, peer) {
      try {
        var c = (peer && chState('media').peers[peer]) || solePeer('media');
        if (!c || !c.dc || c.dc.readyState !== 'open') return;
        var body = p2pBytes(b64);
        var msg = new Uint8Array(4 + body.length);
        msg[0] = (off >>> 24) & 255;
        msg[1] = (off >>> 16) & 255;
        msg[2] = (off >>> 8) & 255;
        msg[3] = off & 255;
        msg.set(body, 4);
        c.dc.send(msg.buffer);
      } catch (e) {}
    },

    // Host -> page: close the peers of one named channel; without a name everything goes
    // down (shutdown — every channel, the fixed ones included). Each peer closes on its
    // own. A DYNAMIC `src:` channel is then dropped entirely: its entry must not outlive
    // the subscription; the fixed channels stay (part of the page). An unknown name is a
    // no-op — it must never take 'media' down with it.
    close: function (channel) {
      var names = channel === undefined ? Object.keys(CH) : [chKey(channel)];
      for (var i = 0; i < names.length; i++) {
        var key = names[i];
        if (!key) continue;
        var st = CH[key];
        for (var id in st.peers) {
          var c = st.peers[id];
          try { if (c.dc) c.dc.close(); } catch (e) {}
          try { if (c.pc) c.pc.close(); } catch (e) {}
        }
        st.peers = {};
        st.pending = [];
        st.mode = key === 'media' ? 'file' : 'page';
        if (key.indexOf('src:') === 0) delete CH[key];
      }
    },

    // Host -> page: which binary format incoming messages use ('page' = frame stream).
    // Channel-level: every peer of the channel speaks the same stream format. An unknown
    // channel has nothing to re-parse — no-op (a `src:` channel is created by connect or
    // the offer that opens it, and starts in 'page' mode anyway).
    pageMode: function (on, channel) { var st = chState(channel); if (st) st.mode = on ? 'page' : 'file'; },

    // Host -> page: an arbitrary control string for the peers of that channel
    // (page_on/off/ack/meta/state) — queued per peer while it is still opening and flushed
    // as soon as that peer is up. With nobody attached at all the newest few wait in the
    // channel's own list so the FIRST viewer still learns the current page_state.
    pageSend: function (json, channel) {
      var name = chKey(channel);
      if (!name) return;
      var st = chState(name);
      var any = false;
      eachPeer(name, function (id) {
        any = true;
        p2pQueueSend(name, id, json);
      });
      if (!any) {
        if (st.pending.length >= 32) st.pending.shift();
        st.pending.push(json);
      }
    },

    // Host -> page (owner): one already-framed binary message (PageFrameWire) to EVERY open
    // peer of that channel — the fan-out behind «много зрителей» (§123 multi-peer).
    frame: function (b64, channel) {
      try {
        var name = chKey(channel);
        if (!name) return false;
        var bytes = p2pBytes(b64);
        var sent = false;
        eachPeer(name, function (id, c) {
          if (c.dc && c.dc.readyState === 'open') {
            try { c.dc.send(bytes.buffer); sent = true; } catch (e) {}
          }
        });
        return sent;
      } catch (e) { return false; }
    },

    state: function () {
      var out = {};
      for (var name in CH) {
        var st = CH[name];
        var peers = {};
        for (var id in st.peers) {
          var c = st.peers[id];
          peers[id] = { role: c.role, open: !!(c.dc && c.dc.readyState === 'open'), fileId: c.fileId };
        }
        out[name] = { mode: st.mode, peers: peers };
      }
      return JSON.stringify(out);
    }
  };

  // §126 (разрез 3): reactions draw INSIDE the page — this surface IS the video page; a Swing
  // or Android view over the native/WebView surface would never paint (the old overlay bug).
  function showReaction(emoji, options) {
    try {
      var o = options || {};
      var host = document.getElementById('pupu-reactions');
      if (!host) {
        host = document.createElement('div');
        host.id = 'pupu-reactions';
        host.style.cssText = 'position:fixed;left:0;top:0;right:0;bottom:0;overflow:hidden;' +
          'pointer-events:none;z-index:2147483647';
        document.body.appendChild(host);
      }
      var max = o.max || 8;
      while (host.childElementCount >= max) host.removeChild(host.firstChild);
      var span = document.createElement('span');
      span.textContent = emoji;
      var dur = o.dur || 2500;
      span.style.cssText = 'position:absolute;bottom:6%;left:' + (10 + Math.random() * 65).toFixed(1) + '%;' +
        'font-size:' + (o.size || 40) + 'px;line-height:1;opacity:' + (o.opacity == null ? 1 : o.opacity) + ';' +
        'transition:transform ' + dur + 'ms linear, opacity ' + dur + 'ms linear;will-change:transform,opacity';
      host.appendChild(span);
      var lift = Math.round((window.innerHeight || 600) * 0.55);
      requestAnimationFrame(function () {
        span.style.transform = 'translateY(-' + lift + 'px) rotate(' + Math.round(Math.random() * 24 - 12) + 'deg)';
        span.style.opacity = '0';
      });
      setTimeout(function () { if (span.parentNode) span.parentNode.removeChild(span); }, dur + 150);
    } catch (e) {}
  }

  window.PupuPlayer = {
    load: function (spec) { try { load(spec); } catch (e) { S.loading = false; S.error = 'Ошибка плеера: ' + e.message; reportStatus(); } },
    clear: function () { try { clear(); } catch (e) {} },
    commands: function (playing, posSec, rate, seek) { try { commands(playing, posSec, rate, seek); } catch (e) {} },
    seek: function (posSec) { try { seek(posSec); } catch (e) {} },
    volume: function (value01, muted) { try { setVolume(value01, muted); } catch (e) {} },
    // §126 (разрез 3): emoji up from the bottom of the video (size, opacity, duration, cap).
    reaction: function (emoji, size, opacity, dur, max) {
      showReaction(emoji, { size: size, opacity: opacity, dur: dur, max: max });
    },
    captions: function (on) { try { setCaptions(on); } catch (e) {} },
    quality: function (level) { try { setQuality(level); } catch (e) {} },
    getState: function () { return JSON.stringify({ hasVideo: S.ready, paused: !S.playing, pos: S.pos, dur: S.dur, rate: S.rate, error: S.error, loading: S.loading }); }
  };

  // 300ms: the position push feeds the host's slider (desktop extrapolates from it, Android
  // displays it directly) and drives frameWatch — 500ms made the web timeline visibly step.
  setInterval(tick, 300);
  report();
  reportStatus();
})();
</script>
</body>
</html>
""".trimIndent()
}
