/*
 * Ad blocking for YouTube's player inside the GadayBox apps.
 *
 * App windows can't run browser extensions such as uBlock Origin, so this does the same kind of work
 * directly: it is injected into YouTube's player frame before the player starts, strips the ad
 * instructions from the player's data (what uBlock's "json-prune" filters do), and skips or hides
 * any ad that still gets through. It does nothing on any other site.
 */
(() => {
  try {
    if (!/(^|\.)youtube(-nocookie)?\.com$/.test(location.hostname)) return;
    if (window.__gadayAdblock) return;
    window.__gadayAdblock = true;

    // 1) Remove the ad instructions from every player response the page parses.
    const AD_KEYS = ["adPlacements", "playerAds", "adSlots", "adBreakHeartbeatParams"];
    const prune = (obj, depth) => {
      if (!obj || typeof obj !== "object" || (depth || 0) > 4) return obj;
      for (const k of AD_KEYS) {
        if (k in obj) { try { delete obj[k]; } catch (_) { obj[k] = undefined; } }
      }
      if (obj.playerResponse) prune(obj.playerResponse, (depth || 0) + 1);
      if (obj.embedded_player_response) prune(obj.embedded_player_response, (depth || 0) + 1);
      return obj;
    };

    // YouTube's watch page hands the player its data through this global, so clean it as it is set.
    try {
      let initial = window.ytInitialPlayerResponse;
      Object.defineProperty(window, "ytInitialPlayerResponse", {
        configurable: true,
        enumerable: true,
        get() { return initial; },
        set(v) { try { prune(v, 0); } catch (_) {} initial = v; },
      });
    } catch (_) {}

    const nativeParse = JSON.parse;
    JSON.parse = function (text, reviver) {
      const value = nativeParse.call(this, text, reviver);
      try {
        if (value && typeof value === "object" &&
            ("adPlacements" in value || "playerAds" in value || "adSlots" in value || "playerResponse" in value)) {
          prune(value, 0);
        }
      } catch (_) {}
      return value;
    };

    if (window.Response && Response.prototype.json) {
      const nativeJson = Response.prototype.json;
      Response.prototype.json = function () {
        return nativeJson.call(this).then((v) => { try { return prune(v, 0); } catch (_) { return v; } });
      };
    }

    // 2) If an ad still shows up, click "Skip" or fast-forward through it, then restore sound and speed.
    let inAd = false;
    let saved = { muted: false, rate: 1 };
    const SKIP = ".ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-container button";
    const tick = () => {
      const player = document.querySelector(".html5-video-player");
      if (!player) return;
      const video = player.querySelector("video");
      if (player.classList.contains("ad-showing")) {
        if (!inAd) { inAd = true; saved = { muted: video ? video.muted : false, rate: 1 }; }
        const btn = document.querySelector(SKIP);
        if (btn) btn.click();
        if (video && isFinite(video.duration) && video.duration > 0) {
          video.muted = true;
          video.playbackRate = 16;
          video.currentTime = Math.max(0, video.duration - 0.1);
        }
      } else if (inAd) {
        inAd = false;
        if (video) { video.muted = saved.muted; video.playbackRate = saved.rate; }
      }
    };
    setInterval(tick, 250);

    // 3) Hide ad overlays and banners.
    const style = document.createElement("style");
    style.textContent =
      ".ytp-ad-overlay-container,.ytp-ad-module,.ytp-ad-image-overlay,.ytp-paid-content-overlay," +
      ".ytp-ce-element,.video-ads{display:none!important}";
    (document.head || document.documentElement).appendChild(style);
  } catch (_) {}
})();
