// Keep the dimensions and hit-testing the carousel needs for scrolling. Apply
// before paint, including to the NEXT slot while it is still outside the screen.
(function (enabled) {
  if (window !== window.top || !/^https:\/\/(?:(?:www|m)\.)?youtube\.com$/.test(location.origin)) return;
  const key = '__youtoShortShield';
  if (window[key]) {
    if (enabled) window[key].refresh();
    else window[key].stop();
    return;
  }
  if (!enabled) return;

  const route = () => /^\/shorts(?:\/|$)/.test(location.pathname);
  const modern = '.ytShortsCarouselPlayerSlot';
  const classic = 'ytm-reel-video-renderer,ytd-reel-video-renderer,ytm-shorts-video-renderer,' +
    'ytd-shorts-video-renderer,ytm-reel-item-renderer,ytm-shorts-item-renderer,.reel-video-in-sequence,' +
    'yt-shorts-video-view-model,ytm-shorts-video-view-model';
  const fallback = 'shorts-video,.shorts-video,.shorts-moveable-container';
  const deck = 'shorts-carousel,.ytShortsCarouselHost,.shorts-carousel,ytm-shorts,ytd-shorts,' +
    'ytm-reel-watch-sequence-renderer,ytd-reel-watch-sequence-renderer,ytm-shorts-surface-renderer,.reel-watch-sequence';
  const paid = 'ytm-reel-ad-renderer,ytd-reel-ad-renderer,ytm-shorts-ad-renderer,ytd-shorts-ad-renderer,' +
    'ytm-shorts-ad-view-model,yt-shorts-ad-view-model,ytm-reel-ad-view-model,yt-reel-ad-view-model,' +
    '[is-ad=""],[is-ad=true],[data-is-ad=true],[data-content-type=ad],[data-is-sponsored=true],[is-sponsored=true],' +
    '.html5-video-player.ad-showing,.html5-video-player.ad-interrupting';
  const metadata = 'reels-ad-metadata-view-model,.ytwReelsAdMetadataViewModelHost,yt-ad-metadata-shape,' +
    '.ytAdMetadataShapeHost,ad-badge-view-model,.ytwAdBadgeViewModelHost,.ytBadgeShapeAd,' +
    'ytm-ad-badge-renderer,ytd-ad-badge-renderer,yt-ad-badge-view-model,ytm-ad-badge-view-model,' +
    'ytm-ad-player-overlay-renderer,ytd-ad-player-overlay-renderer,ytm-reel-ad-overlay-renderer,' +
    'ytd-reel-ad-overlay-renderer,ytm-shorts-ad-overlay-renderer,ytd-shorts-ad-overlay-renderer,' +
    'ytm-promoted-sparkles-web-renderer,ytd-promoted-sparkles-web-renderer,.ytAdBadgeViewModelHost,' +
    '.ad-badge,.ytp-ad-simple-ad-badge,.video-ads.ytp-ad-module .ytp-ad-text';
  const label = 'ytm-metadata-badge-renderer,ytd-metadata-badge-renderer,yt-badge-shape,' +
    '.badge-shape-wiz__text,.metadata-badge,.ytBadgeShapeHost';
  const adText = /^(sponsored|advertisement|ad|प्रायोजित|विज्ञापन|إعلان|مموّل|ممول)$/i;
  const slots = 'ytm-ad-slot-renderer,ytd-ad-slot-renderer,ad-slot-renderer,yt-ad-slot-renderer,' +
    'ytm-promoted-video-renderer,ytd-promoted-video-renderer';
  const marker = [paid,metadata,label,slots].join(',');
  const cards = [modern,classic,fallback].join(',');
  const ignored = 'dialog,[role=dialog],[aria-modal=true],ytm-bottom-sheet-renderer,' +
    'ytm-comment-thread-renderer,ytd-comment-thread-renderer,ytm-paid-content-overlay-renderer,' +
    'ytd-paid-content-overlay-renderer,ytm-shopping-overlay-renderer,ytd-shopping-overlay-renderer';
  const attr = 'data-youto-shorts-ad';
  const waiting = 'data-youto-shorts-loading';
  const masked = '[' + attr + '],[' + waiting + ']';
  const style = document.createElement('style');
  style.textContent = masked + '{filter:opacity(0)!important;transition:none!important}';
  const covered = new Set();
  const pending = new Map();
  const sources = new WeakMap();
  // A carousel can attach a new media source a frame or two before the overlay.
  // Only buffer the beginning of an unclassified load, never a resume or a seek.
  function release(card) {
    clearTimeout(pending.get(card));
    pending.delete(card);
    card.removeAttribute(waiting);
  }
  function onLoad(video) {
    const card = video.closest(modern);
    const src = video.getAttribute('src') || video.currentSrc;
    if (!card || !src || sources.get(video) === src) return;
    sources.set(video,src);
    if (covered.has(card) || card.querySelector('a[href^="/@"],ytm-reel-metapanel-renderer')) return;
    if (pending.has(card)) release(card);
    card.setAttribute(waiting,'');
    silence(video);
    pending.set(card,setTimeout(() => { release(card); refresh(); },180));
  }
  // The app owns media.muted for tab switching. Never start, pause or seek a video here.
  const volumes = new Map();
  function silence(media) {
    if (!volumes.has(media)) volumes.set(media, media.volume);
    if (media.volume !== 0) media.volume = 0;
  }
  function restore() {
    for (const [media, original] of volumes) {
      if (media.isConnected && media.closest(masked)) continue;
      volumes.delete(media);
      if (media.volume === 0) media.volume = original;
    }
  }
  function owner(el) {
    const reel = el.closest(modern) || el.closest(classic) || el.closest(fallback);
    if (reel) return reel;
    // A full-page standalone paid item, or a legacy reel with a plain div wrapper.
    const parent = el.closest(deck);
    if (!parent || el === parent) return null;
    if (el.matches(paid + ',' + slots)) return el;
    for (let p = el.parentElement; p && p !== parent; p = p.parentElement) {
      if (p.querySelector('video')) return p.querySelectorAll('video').length === 1 ? p : null;
    }
    return null;
  }
  function qualifies(el, card) {
    if (!card || el.closest(ignored)) return false;
    if (el.matches(label) && !el.matches(metadata) &&
        !adText.test((el.getAttribute('aria-label') || '').trim()) && !adText.test(el.textContent.trim())) return false;
    // An inactive adjacent slot may itself be aria-hidden. A hidden badge inside
    // a regular video, however, must not turn that video into an ad.
    for (let p = el; p && p !== card; p = p.parentElement) {
      if (p.hidden || p.getAttribute('aria-hidden') === 'true') return false;
      const css = getComputedStyle(p);
      if (css.display === 'none' || css.visibility === 'hidden' || +css.opacity === 0) return false;
    }
    if (el !== card && el.matches(slots) && !el.querySelector('video') &&
        el.getBoundingClientRect().height < innerHeight * .55) return false;
    return true;
  }
  function cover(card) {
    covered.add(card);
    if (!card.hasAttribute(attr)) card.setAttribute(attr,'');
    card.querySelectorAll('video,audio').forEach(silence);
  }
  function sync(found) {
    for (const card of pending.keys()) {
      if (!active || !card.isConnected || found.has(card) ||
          card.querySelector('a[href^="/@"],ytm-reel-metapanel-renderer')) release(card);
    }
    for (const card of covered) {
      if (found.has(card)) continue;
      card.removeAttribute(attr);
      covered.delete(card);
    }
    found.forEach(cover);
    restore();
  }
  let active = false;
  function refresh() {
    active = route();
    if (!active) { sync(new Set()); return; }
    const root = document.head || document.documentElement;
    if (root && !style.isConnected) root.appendChild(style);
    const found = new Set();
    for (const el of document.querySelectorAll(marker)) {
      const card = owner(el);
      if (!found.has(card) && qualifies(el,card)) found.add(card);
    }
    sync(found);
  }
  function mediaEvent(e) {
    if (!route() || !e.target.matches('video,audio')) return;
    if (e.type !== 'volumechange') refresh();
    if (e.type === 'loadstart' && e.target.matches('video')) onLoad(e.target);
    if (e.target.closest(masked)) silence(e.target);
  }
  // A transparent CTA must not receive a tap. Leave the native scroll gesture
  // intact. Only the player's own skip control may be activated by the probe.
  function blockClick(e) {
    if (!e.target.closest || !e.target.closest(masked)) return;
    if (!e.isTrusted && e.target.matches('button.ytp-ad-skip-button,button.ytp-ad-skip-button-modern,' +
        'button.ytp-skip-ad-button,ytm-skip-ad-button-renderer button') &&
        !e.target.closest('a,[href],form,[role=link]')) return;
    e.preventDefault();
    e.stopImmediatePropagation();
  }
  const observer = new MutationObserver(changes => {
    if (active !== route()) { refresh(); return; }
    if (!active) return;
    // Ignore playback time, animation and unrelated mutations in the page shell.
    for (const m of changes) {
      const el = m.target.nodeType === 1 ? m.target : m.target.parentElement;
      if (m.type === 'characterData' && !(el && el.closest(label))) continue;
      if (m.type === 'attributes' && el && !el.matches(marker + ',' + cards + ',' + masked) &&
          !el.closest(masked) && !el.querySelector(marker)) continue;
      if (m.type === 'childList' && !m.removedNodes.length && el && !el.closest(label + ',' + masked) &&
          !Array.from(m.addedNodes).some(n => n.nodeType === 1 && (n.matches(marker) || n.querySelector(marker)))) continue;
      refresh();
      break;
    }
  });
  const mediaEvents = ['loadstart','play','playing','loadedmetadata','volumechange'];
  const nav = ['popstate','pageshow','yt-navigate-finish','yt-page-data-updated'];
  function centerCovered() {
    for (const card of covered) {
      const r = card.getBoundingClientRect();
      if (r.left < innerWidth/2 && r.right > innerWidth/2 &&
          r.top < innerHeight/2 && r.bottom > innerHeight/2) return true;
    }
    return false;
  }
  window[key] = {refresh, centerCovered, stop() {
    observer.disconnect();
    active=false;
    mediaEvents.forEach(name => document.removeEventListener(name,mediaEvent,true));
    nav.forEach(name => window.removeEventListener(name,refresh,true));
    window.removeEventListener('click',blockClick,true);
    sync(new Set());
    style.remove();
    delete window[key];
  }};
  observer.observe(document,{subtree:true,childList:true,characterData:true,
    attributeFilter:['class','hidden','aria-label','aria-hidden','is-ad','is-sponsored','data-is-ad',
                     'data-is-sponsored','data-content-type']});
  mediaEvents.forEach(name => document.addEventListener(name,mediaEvent,true));
  nav.forEach(name => window.addEventListener(name,refresh,true));
  window.addEventListener('click',blockClick,true);
  refresh();
})
