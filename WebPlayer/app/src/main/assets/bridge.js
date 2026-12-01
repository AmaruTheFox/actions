(function () {
  if (window.__wpInstalled) return;
  window.__wpInstalled = true;

  var handlers = {};
  var media = [];
  var pos = null;          // {d, p, r, t} из mediaSession.setPositionState
  var lastPlaying = false;
  var ms = navigator.mediaSession;

  if (ms) {
    try {
      var origSet = ms.setActionHandler.bind(ms);
      ms.setActionHandler = function (a, h) {
        handlers[a] = h;
        try { origSet(a, h); } catch (e) {}
      };
    } catch (e) {}
    try {
      if (ms.setPositionState) {
        var origPos = ms.setPositionState.bind(ms);
        ms.setPositionState = function (st) {
          if (st && st.duration) {
            pos = { d: st.duration, p: st.position || 0, r: st.playbackRate || 1, t: Date.now() };
          } else {
            pos = null;
          }
          try { origPos(st); } catch (e) {}
        };
      }
    } catch (e) {}
  }

  // Запоминаем все медиа-элементы, даже не вставленные в DOM
  var origPlay = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function () {
    if (media.indexOf(this) < 0) media.push(this);
    return origPlay.apply(this, arguments);
  };

  function isPlaying() {
    var i, m;
    for (i = 0; i < media.length; i++) {
      m = media[i];
      if (!m.paused && !m.ended) return true;
    }
    var els = document.querySelectorAll('audio,video');
    for (i = 0; i < els.length; i++) {
      if (!els[i].paused && !els[i].ended) return true;
    }
    if (media.length === 0 && ms && ms.playbackState === 'playing') return true;
    return false;
  }

  function clickSel(s) {
    var b = document.querySelector(s);
    if (b) { b.click(); return true; }
    return false;
  }

  window.__wpAction = function (a, arg) {
    var playing = isPlaying();
    if (a === 'playpause') a = playing ? 'pause' : 'play';
    if (a === 'play' && playing) return;
    if (a === 'pause' && !playing) return;

    var h = handlers[a];
    if (h) {
      try {
        h(a === 'seekto' ? { action: a, seekTime: arg } : { action: a });
        return;
      } catch (e) {}
    }
    if (a === 'play' || a === 'pause') clickSel('[data-testid="control-button-playpause"]');
    else if (a === 'nexttrack') clickSel('[data-testid="control-button-skip-forward"]');
    else if (a === 'previoustrack') clickSel('[data-testid="control-button-skip-back"]');
    else if (a === 'seekto') {
      for (var i = 0; i < media.length; i++) {
        try { media[i].currentTime = arg; } catch (e) {}
      }
    }
  };

  function report() {
    try {
      var md = ms ? ms.metadata : null;
      var title = md && md.title ? md.title : '';
      var artist = md && md.artist ? md.artist : '';
      var art = '';
      if (md && md.artwork && md.artwork.length) {
        art = md.artwork[md.artwork.length - 1].src || '';
      }
      if (!title && document.title.indexOf(' • ') > 0) {
        var parts = document.title.split(' • ');
        title = parts[0];
        artist = parts.slice(1).join(' • ');
      }

      var playing = isPlaying();
      var d = -1, p = -1;
      if (pos) {
        var now = Date.now();
        if (lastPlaying) pos.p += (now - pos.t) / 1000 * pos.r;
        pos.t = now;
        d = pos.d;
        p = Math.min(pos.p, pos.d);
      } else {
        for (var i = 0; i < media.length; i++) {
          var m = media[i];
          if (isFinite(m.duration) && m.duration > 0) { d = m.duration; p = m.currentTime; break; }
        }
      }
      lastPlaying = playing;

      WebPlayerBridge.update(String(title), String(artist), String(art), playing, d, p);
    } catch (e) {}
  }

  setInterval(report, 1000);
})();
