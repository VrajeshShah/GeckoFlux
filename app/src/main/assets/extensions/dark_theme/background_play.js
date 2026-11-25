// GeckoFlux Background Playback Enabler
// Uses Gecko's official wrappedJSObject Xray bridge (matching Mozilla's video-bg-play pattern)
// to prevent YouTube and YouTube Music from pausing when hidden or when the screen is turned off.
(function() {
  'use strict';

  function applyFocusAndVisibilityOverride(doc, win) {
    if (!doc) return;
    try {
      Object.defineProperties(doc, {
        'hidden': { value: false, writable: false, configurable: true },
        'visibilityState': { value: 'visible', writable: false, configurable: true },
        'webkitHidden': { value: false, writable: false, configurable: true },
        'webkitVisibilityState': { value: 'visible', writable: false, configurable: true }
      });
    } catch (e) {}

    try {
      doc.hasFocus = function() { return true; };
    } catch (e) {}

    if (win && win.Document && win.Document.prototype) {
      try {
        Object.defineProperties(win.Document.prototype, {
          'hidden': { value: false, writable: false, configurable: true },
          'visibilityState': { value: 'visible', writable: false, configurable: true },
          'webkitHidden': { value: false, writable: false, configurable: true },
          'webkitVisibilityState': { value: 'visible', writable: false, configurable: true }
        });
        win.Document.prototype.hasFocus = function() { return true; };
      } catch (e) {}
    }
  }

  // 1. Primary mechanism: Override page-world and content-script DOM
  var targetDoc = (typeof document !== 'undefined' && document.wrappedJSObject) 
      ? document.wrappedJSObject 
      : document;
  var targetWin = (typeof window !== 'undefined' && window.wrappedJSObject)
      ? window.wrappedJSObject
      : window;

  applyFocusAndVisibilityOverride(targetDoc, targetWin);
  if (typeof document !== 'undefined') {
    applyFocusAndVisibilityOverride(document, window);
  }

  // 2. Intercept visibilitychange and blur in capture phase
  function blockEvent(evt) {
    evt.stopImmediatePropagation();
  }

  window.addEventListener('visibilitychange', blockEvent, true);
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', blockEvent, true);
  }

  window.addEventListener('blur', function(evt) {
    if (evt.target === window || evt.target === document) {
      evt.stopImmediatePropagation();
    }
  }, true);

  // 3. User activity ping: Prevents YouTube's idle timeout ("Are you still watching?")
  // Only runs when media playback is actively ongoing to prevent battery drain.
  var activityTimeout = null;

  function pressActivityKey() {
    try {
      var event = new KeyboardEvent('keydown', {
        bubbles: true,
        cancelable: true,
        keyCode: 18,
        which: 18
      });
      (targetDoc || document).dispatchEvent(event);
    } catch (e) {}
  }

  function dismissConfirmDialog() {
    try {
      var doc = targetDoc || document;
      var confirmBtn = doc.querySelector('ytmusic-you-there-renderer paper-button') ||
                       doc.querySelector('ytmusic-you-there-renderer #confirm-button') ||
                       doc.querySelector('yt-confirm-dialog-renderer #confirm-button') ||
                       doc.querySelector('#confirm-button.yt-button-renderer');
      if (confirmBtn && confirmBtn.offsetParent !== null) {
        confirmBtn.click();
      }
    } catch (e) {}
  }

  function isAnyVideoPlaying() {
    try {
      var doc = targetDoc || document;
      var videos = doc.querySelectorAll('video');
      for (var i = 0; i < videos.length; i++) {
        var v = videos[i];
        if (!v.paused && !v.ended && v.readyState > 2) {
          return true;
        }
      }
    } catch (e) {}
    return false;
  }

  function scheduleNextActivityPing() {
    if (activityTimeout) {
      clearTimeout(activityTimeout);
      activityTimeout = null;
    }
    if (!isAnyVideoPlaying()) {
      return;
    }
    var delay = 60000 + Math.floor(Math.random() * 10000 - 5000); // 60s +/- 5s
    activityTimeout = window.setTimeout(function() {
      if (isAnyVideoPlaying()) {
        pressActivityKey();
        dismissConfirmDialog();
        scheduleNextActivityPing();
      }
    }, delay);
  }

  window.addEventListener('play', function() {
    scheduleNextActivityPing();
  }, true);

  window.addEventListener('playing', function() {
    scheduleNextActivityPing();
  }, true);

  window.addEventListener('pause', function() {
    if (!isAnyVideoPlaying() && activityTimeout) {
      clearTimeout(activityTimeout);
      activityTimeout = null;
    }
  }, true);

  // 4. YouTube Music Queue Auto-Advance Watchdog
  // When a track ends on music.youtube.com, ensure playback advances even if screen is off
  window.addEventListener('ended', function() {
    if (!isAnyVideoPlaying() && activityTimeout) {
      clearTimeout(activityTimeout);
      activityTimeout = null;
    }

    if (window.location.hostname.indexOf('music.youtube.com') !== -1) {
      // Allow 1.5 seconds for YouTube Music's native queue to advance
      window.setTimeout(function() {
        if (!isAnyVideoPlaying()) {
          var doc = targetDoc || document;
          var nextBtn = doc.querySelector('.next-button') ||
                        doc.querySelector('ytmusic-player-bar .next-button') ||
                        doc.querySelector('tp-yt-paper-icon-button.next-button') ||
                        doc.querySelector('#right-controls .next-button');
          var isDisabled = nextBtn && (
            nextBtn.disabled === true ||
            nextBtn.hasAttribute('disabled') ||
            nextBtn.getAttribute('aria-disabled') === 'true'
          );
          if (nextBtn && !isDisabled) {
            nextBtn.click();
          }
        }
      }, 1500);
    }
  }, true);
})();
