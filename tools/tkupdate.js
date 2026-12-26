/* Forced in-app update.
   Every page (except Update.html) asks the native Updater plugin which version is installed,
   reads version.json from the latest GitHub release, and if it is newer sends the person to
   Update.html, which downloads and installs the new APK inside the app. The app stays blocked
   (even offline) until the newer version is installed. In a browser (not the phone app) this
   does nothing. */
(function () {
  'use strict';
  var REMOTE = 'https://github.com/mosamy2/apk/releases/latest/download/version.json';
  var KEY = 'tk_upd', AT = 'tk_upd_at', EVERY = 3 * 60 * 1000;
  var P = null;
  function native() { try { return !!(window.Capacitor && window.Capacitor.isNativePlatform && window.Capacitor.isNativePlatform()); } catch (e) { return false; } }
  function plugin() {
    if (P) return P;
    if (!native()) return null;
    var C = window.Capacitor;
    try { if (typeof C.registerPlugin === 'function') P = (C.Plugins && C.Plugins.Updater) || C.registerPlugin('Updater'); } catch (e) {}
    if (!P && typeof C.nativePromise === 'function') {
      var call = function (m) { return function (o) { return C.nativePromise('Updater', m, o || {}); }; };
      P = {}; ['getInfo', 'fetchJson', 'download', 'canInstall', 'openInstallSettings', 'install'].forEach(function (m) { P[m] = call(m); });
    }
    return P;
  }
  function load() { try { var v = JSON.parse(window.localStorage.getItem(KEY)); return v && +v.code > 0 ? v : null; } catch (e) { return null; } }
  function save(v) { try { if (v) window.localStorage.setItem(KEY, JSON.stringify(v)); else window.localStorage.removeItem(KEY); } catch (e) {} }
  function valid(j) { return j && +j.code > 0 && typeof j.url === 'string' && /^https:\/\/github\.com\/mosamy2\/apk\//.test(j.url) ? j : null; }
  function installed() {
    var p = plugin(); if (!p) return Promise.resolve(null);
    return p.getInfo().then(function (r) { return r && +r.code > 0 ? { code: +r.code, name: r.name || '' } : null; }).catch(function () { return null; });
  }
  function remote() {
    var p = plugin(); if (!p) return Promise.resolve(null);
    return p.fetchJson({ url: REMOTE + '?t=' + Date.now() }).then(function (r) { try { return valid(JSON.parse(r && r.json)); } catch (e) { return null; } }).catch(function () { return null; });
  }
  var busy = null;
  var TKU = {
    native: native, plugin: plugin, installed: installed, pending: load,
    /* resolves to { need, cur, next }; force = always ask GitHub */
    check: function (force) {
      if (busy && !force) return busy;
      busy = installed().then(function (cur) {
        if (!cur) return { need: false };
        var p = load();
        if (p && cur.code >= +p.code) { save(null); p = null; }
        var last = 0; try { last = +(window.localStorage.getItem(AT) || 0); } catch (e) {}
        if (!force && !p && Date.now() - last < EVERY) return { need: false, cur: cur };
        return remote().then(function (r) {
          try { window.localStorage.setItem(AT, String(Date.now())); } catch (e) {}
          if (r && +r.code > cur.code) { save(r); return { need: true, cur: cur, next: r }; }
          if (r) { save(null); return { need: false, cur: cur, next: r }; }
          p = load(); // offline or GitHub unreachable: keep any update already known to be required
          return { need: !!p, cur: cur, next: p };
        });
      }).then(function (s) { busy = null; return s; }, function () { busy = null; return { need: false }; });
      return busy;
    },
    gate: function () {
      if (/Update\.html$/.test(window.location.pathname) || !native()) return;
      TKU.check(false).then(function (s) { if (s.need) window.location.replace('Update.html'); });
    }
  };
  window.TKU = TKU;
  TKU.gate();
  document.addEventListener('visibilitychange', function () { if (document.visibilityState === 'visible') TKU.gate(); });
})();
