(function() {
  try {
    var prefMatch = document.cookie.match(/(?:^|;\s*)PREF=([^;]*)/);
    var currentPref = prefMatch ? prefMatch[1] : '';
    var params = currentPref ? currentPref.split('&').filter(function(p) { return p && !p.startsWith('f6='); }) : [];
    if (!currentPref.split('&').includes('f6=400')) {
      params.push('f6=400');
      var expiry = new Date(Date.now() + 365 * 24 * 60 * 60 * 1000).toUTCString();
      document.cookie = "PREF=" + params.join('&') + "; domain=.youtube.com; path=/; expires=" + expiry + "; SameSite=Lax";
    }
    if (document.documentElement) {
      document.documentElement.setAttribute('dark', 'true');
    }
  } catch (e) {
    // Ignore any security restrictions
  }
})();
