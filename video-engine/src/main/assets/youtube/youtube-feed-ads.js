// Main document only. Keep the player, the search header and the active Shorts detector intact.
(function (enabled, slots) {
  if (self !== top || !/(^|\.)(youtube\.com|youtube-nocookie\.com|youtu\.be)\.?$/i.test(location.hostname)) return;
  const key = '__youtoFeedAds281';
  const previous = window[key];
  if (previous) {
    if (enabled) previous.repair();
    else previous.stop();
    return;
  }
  if (!enabled) return;

  const reels = 'ytm-reel-video-renderer,ytd-reel-video-renderer,ytm-shorts-video-renderer,ytd-shorts-video-renderer,' +
    'ytm-shorts,ytd-shorts,shorts-carousel,.shorts-carousel,.ytShortsCarouselHost,.ytShortsCarouselPlayerSlot,' +
    'shorts-video,.shorts-video,.shorts-moveable-container,ytm-reel-watch-sequence-renderer,ytd-reel-watch-sequence-renderer,' +
    'ytm-shorts-surface-renderer,.reel-watch-sequence';
  const cards = 'ytm-rich-item-renderer,ytd-rich-item-renderer,ytm-video-with-context-renderer,' +
    'ytm-compact-video-renderer,ytd-compact-video-renderer,ytm-video-renderer,ytd-video-renderer,' +
    'ytm-rich-grid-media,ytd-rich-grid-media,yt-lockup-view-model,ytm-lockup-view-model';
  const badges = 'ytm-metadata-badge-renderer,ytd-metadata-badge-renderer,yt-badge-shape,' +
    '.badge-shape-wiz__text,.metadata-badge,.ytBadgeShapeHost';
  const markers = 'yt-ad-badge-view-model,ytm-ad-badge-view-model,ad-badge-view-model,' +
    'ytm-ad-badge-renderer,ytd-ad-badge-renderer,.ytAdBadgeViewModelHost,.ytwAdBadgeViewModelHost,' +
    'yt-ad-metadata-shape,.ytAdMetadataShapeHost,.ytBadgeShapeAd,[data-youto-ad-badge],' +
    'a[href^="https://www.googleadservices.com/pagead/aclk"],a[href^="https://googleads.g.doubleclick.net/aclk"]';
  const hide = '{display:none!important}';
  const outsideReels = ':not(:is(' + reels + ') *)';
  const style = document.createElement('style');
  style.id = 'youto-youtube-feed-ads';
  // Never hide a whole section that could contain ordinary videos as well.
  style.textContent = '#masthead-ad,#player-ads,#panels > ytd-ad-slot-renderer' + hide +
    ':is(' + slots + ')' + outsideReels + hide +
    ':is(' + cards + ')' + outsideReels + ':has(:is(' + slots + ',' + markers + '))' + hide;
  function repair() {
    if (style.isConnected) return;
    const parent = document.head || document.documentElement;
    if (parent) parent.appendChild(style);
  }
  // Match only an exact ad disclosure on a badge. Never scan titles, descriptions or brand names.
  function mark(el) {
    const paid = /^(sponsored|advertisement|ad|प्रायोजित|विज्ञापन|إعلان|مموّل|ممول)$/i;
    const ad = paid.test((el.getAttribute('aria-label') || '').trim()) || paid.test(el.textContent.trim());
    el.toggleAttribute('data-youto-ad-badge', ad);
  }
  function inspect(node) {
    if (node.nodeType !== 1) return;
    if (node.matches(badges)) mark(node);
    node.querySelectorAll(badges).forEach(mark);
  }
  // A single observer handles parser insertions, lazy Home cards, recycled badges and SPA updates.
  // No polling, frame callbacks, document-wide rescans or playback changes.
  const watcher = new MutationObserver(changes => {
    repair();
    for (const change of changes) {
      const node = change.target;
      if (node.nodeType === 1 && node.matches(badges)) mark(node);
      if (change.type === 'characterData') {
        const label = node.parentElement && node.parentElement.closest(badges);
        if (label) mark(label);
      } else if (change.type === 'childList') {
        change.addedNodes.forEach(inspect);
      }
    }
  });
  window[key] = { repair, stop() {
    watcher.disconnect();
    style.remove();
    document.querySelectorAll('[data-youto-ad-badge]').forEach(e => e.removeAttribute('data-youto-ad-badge'));
    delete window[key];
  }};
  repair();
  document.querySelectorAll(badges).forEach(mark);
  watcher.observe(document, { childList:true, subtree:true, characterData:true, attributeFilter:['aria-label'] });
})
